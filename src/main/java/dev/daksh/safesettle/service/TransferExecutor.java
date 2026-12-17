package dev.daksh.safesettle.service;

import dev.daksh.safesettle.api.TransferRequest;
import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.domain.EntryDirection;
import dev.daksh.safesettle.domain.TransferStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The money path, in one Postgres transaction:
 *
 *   1. insert the transfer row (INITIATED)
 *   2. claim the idempotency key (unique primary key: a concurrent duplicate blocks here)
 *   3. lock both accounts FOR UPDATE, in id order
 *   4. debit, write the DEBIT leg, INITIATED -> DEBITED
 *   5. credit, write the CREDIT leg, DEBITED -> CREDITED -> SETTLED
 *   6. insert the outbox row and store the response on the key
 *
 * Any failure rolls back all six. There is no second write to make later and nothing to
 * compensate, which is why a crash between the two legs leaves nothing behind.
 */
@Component
public class TransferExecutor {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<CrashHook> crashHooks;
    private final BalanceCacheInvalidator cacheInvalidator;

    public TransferExecutor(JdbcTemplate jdbc, ObjectMapper objectMapper, ObjectProvider<CrashHook> crashHooks,
                            BalanceCacheInvalidator cacheInvalidator) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.crashHooks = crashHooks;
        this.cacheInvalidator = cacheInvalidator;
    }

    @Transactional
    public TransferResponse execute(String idempotencyKey, String requestHash, TransferRequest request) {
        if (request.fromAccountId().equals(request.toAccountId())) {
            throw new InvalidTransferException("fromAccountId and toAccountId must differ");
        }
        if (request.amountMinor() <= 0) {
            throw new InvalidTransferException("amountMinor must be positive");
        }
        return settle(idempotencyKey, requestHash, request.fromAccountId(), request.toAccountId(),
                request.amountMinor(), request.currency().toUpperCase(), null);
    }

    /**
     * A reversal is a second transaction, not a deleted row: a compensating transfer with
     * reversal_of set, and the original marked REVERSED. The pair stays visible in the ledger,
     * which is the whole point of an audit trail.
     */
    @Transactional
    public TransferResponse reverse(UUID originalId, String idempotencyKey, String requestHash) {
        List<Map<String, Object>> originals = jdbc.queryForList("""
                select id, from_account_id, to_account_id, amount_minor, currency, status, reversal_of
                  from transfers where id = ? for update
                """, originalId);
        if (originals.isEmpty()) {
            throw new TransferNotFoundException(originalId);
        }
        Map<String, Object> original = originals.get(0);
        String status = (String) original.get("status");
        if ("REVERSED".equals(status)) {
            throw new AlreadyReversedException(originalId);
        }
        if (!"SETTLED".equals(status)) {
            throw new InvalidTransferException("transfer " + originalId + " is " + status + ", only SETTLED can be reversed");
        }
        if (original.get("reversal_of") != null) {
            throw new InvalidTransferException("transfer " + originalId + " is itself a reversal and cannot be reversed");
        }

        long originalFrom = ((Number) original.get("from_account_id")).longValue();
        long originalTo = ((Number) original.get("to_account_id")).longValue();
        long amount = ((Number) original.get("amount_minor")).longValue();
        String currency = ((String) original.get("currency")).trim();

        TransferResponse reversal = settle(idempotencyKey, requestHash, originalTo, originalFrom,
                amount, currency, originalId);

        // Guarded, so a concurrent second reversal fails loudly instead of double-refunding.
        int marked = jdbc.update("update transfers set status = 'REVERSED' where id = ? and status = 'SETTLED'",
                originalId);
        if (marked != 1) {
            throw new IllegalStateException("transfer " + originalId + " was not SETTLED when the reversal committed");
        }
        return reversal;
    }

    private TransferResponse settle(String idempotencyKey, String requestHash, Long fromAccountId,
                                    Long toAccountId, long amountMinor, String currency, UUID reversalOf) {
        long requestFrom = fromAccountId;
        long requestTo = toAccountId;
        long requestAmount = amountMinor;

        // Lock both accounts first, in id order, before anything else touches them. Two
        // transfers between the same pair queue here instead of deadlocking, and an unknown
        // account is a 404 before a single row is written.
        long firstId = Math.min(requestFrom, requestTo);
        long secondId = Math.max(requestFrom, requestTo);
        Map<String, Object> first = lockAccount(firstId);
        Map<String, Object> second = lockAccount(secondId);
        Map<String, Object> from = firstId == requestFrom ? first : second;
        Map<String, Object> to = firstId == requestFrom ? second : first;

        requireCurrency(from, currency, requestFrom);
        requireCurrency(to, currency, requestTo);

        long available = ((Number) from.get("balance_minor")).longValue()
                + ((Number) from.get("overdraft_minor")).longValue();
        if (available < requestAmount) {
            throw new InsufficientFundsException(requestFrom,
                    ((Number) from.get("balance_minor")).longValue(), requestAmount);
        }

        UUID transferId = UUID.randomUUID();
        jdbc.update("""
                insert into transfers (id, from_account_id, to_account_id, amount_minor, currency, status, reversal_of)
                values (?, ?, ?, ?, ?, 'INITIATED', ?)
                """, transferId, requestFrom, requestTo, requestAmount, currency, reversalOf);

        // Claim the key before any money moves. A duplicate request blocks on this primary key
        // until the first transaction commits, then fails and is answered from the stored body.
        jdbc.update("""
                insert into idempotency_keys (key, request_hash, transfer_id, response_status, response_body)
                values (?, ?, ?, 201, '{}'::jsonb)
                """, idempotencyKey, requestHash, transferId);

        // The floor is enforced twice: here and by the balance_floor CHECK in the schema.
        int debited = jdbc.update("""
                update accounts set balance_minor = balance_minor - ?
                 where id = ? and balance_minor - ? >= -overdraft_minor
                """, requestAmount, requestFrom, requestAmount);
        if (debited != 1) {
            throw new InsufficientFundsException(requestFrom,
                    ((Number) from.get("balance_minor")).longValue(), requestAmount);
        }
        long fromBalanceAfter = balanceOf(requestFrom);
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, ?, ?, ?, ?)
                """, transferId, requestFrom, EntryDirection.DEBIT.name(),
                requestAmount, currency, fromBalanceAfter);
        transition(transferId, TransferStatus.INITIATED, TransferStatus.DEBITED);

        // Seam for the crash test: the transaction is now open with the debit written and the
        // credit not yet. A no-op bean is registered in production.
        crashHooks.ifAvailable(hook -> hook.betweenLegs(transferId));

        jdbc.update("""
                update accounts set balance_minor = balance_minor + ?
                 where id = ?
                """, requestAmount, requestTo);
        long toBalanceAfter = balanceOf(requestTo);
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, ?, ?, ?, ?)
                """, transferId, requestTo, EntryDirection.CREDIT.name(),
                requestAmount, currency, toBalanceAfter);
        transition(transferId, TransferStatus.DEBITED, TransferStatus.CREDITED);
        transition(transferId, TransferStatus.CREDITED, TransferStatus.SETTLED);

        TransferResponse response = readResponse(transferId);
        jdbc.update("""
                insert into outbox (transfer_id, event_type, payload)
                values (?, 'transfer.settled', ?::jsonb)
                """, transferId, eventPayload(response));
        jdbc.update("""
                update idempotency_keys set response_status = 201, response_body = ?::jsonb
                 where key = ?
                """, json(response), idempotencyKey);

        cacheInvalidator.evictAfterCommit(requestFrom, requestTo);
        return response;
    }

    private Map<String, Object> lockAccount(long accountId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, currency, balance_minor, overdraft_minor from accounts where id = ? for update",
                accountId);
        if (rows.isEmpty()) {
            throw new AccountNotFoundException(accountId);
        }
        return rows.get(0);
    }

    private void requireCurrency(Map<String, Object> account, String currency, Long accountId) {
        String actual = ((String) account.get("currency")).trim();
        if (!actual.equals(currency)) {
            throw new InvalidTransferException("account " + accountId + " is " + actual + ", transfer is " + currency);
        }
    }

    private long balanceOf(long accountId) {
        Long balance = jdbc.queryForObject("select balance_minor from accounts where id = ?", Long.class, accountId);
        return balance == null ? 0 : balance;
    }

    /** Every transition is guarded by the expected current state and its row count is checked. */
    private void transition(UUID transferId, TransferStatus expected, TransferStatus next) {
        int moved = jdbc.update("""
                update transfers
                   set status = ?,
                       settled_at = case when ? = 'SETTLED' then now() else settled_at end
                 where id = ? and status = ?
                """, next.name(), next.name(), transferId, expected.name());
        if (moved != 1) {
            throw new IllegalStateException("transfer " + transferId + " was not in " + expected
                    + ", cannot move to " + next);
        }
    }

    private TransferResponse readResponse(UUID transferId) {
        return jdbc.queryForObject("""
                select id, status, from_account_id, to_account_id, amount_minor, currency, created_at, settled_at
                  from transfers where id = ?
                """, (rs, rowNum) -> new TransferResponse(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getLong("from_account_id"),
                rs.getLong("to_account_id"),
                rs.getLong("amount_minor"),
                rs.getString("currency").trim(),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("settled_at")),
                false), transferId);
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private String eventPayload(TransferResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("transferId", response.id().toString());
        body.put("fromAccountId", response.fromAccountId());
        body.put("toAccountId", response.toAccountId());
        body.put("amountMinor", response.amountMinor());
        body.put("currency", response.currency());
        body.put("status", response.status());
        body.put("occurredAt", Instant.now().toString());
        return json(body);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise " + value.getClass().getSimpleName(), e);
        }
    }
}
