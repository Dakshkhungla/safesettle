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

    public TransferExecutor(JdbcTemplate jdbc, ObjectMapper objectMapper, ObjectProvider<CrashHook> crashHooks) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.crashHooks = crashHooks;
    }

    @Transactional
    public TransferResponse execute(String idempotencyKey, String requestHash, TransferRequest request) {
        if (request.fromAccountId().equals(request.toAccountId())) {
            throw new InvalidTransferException("fromAccountId and toAccountId must differ");
        }
        if (request.amountMinor() <= 0) {
            throw new InvalidTransferException("amountMinor must be positive");
        }
        String currency = request.currency().toUpperCase();

        // Lock both accounts first, in id order, before anything else touches them. Two
        // transfers between the same pair queue here instead of deadlocking, and an unknown
        // account is a 404 before a single row is written.
        long firstId = Math.min(request.fromAccountId(), request.toAccountId());
        long secondId = Math.max(request.fromAccountId(), request.toAccountId());
        Map<String, Object> first = lockAccount(firstId);
        Map<String, Object> second = lockAccount(secondId);
        Map<String, Object> from = firstId == request.fromAccountId() ? first : second;
        Map<String, Object> to = firstId == request.fromAccountId() ? second : first;

        requireCurrency(from, currency, request.fromAccountId());
        requireCurrency(to, currency, request.toAccountId());

        long available = ((Number) from.get("balance_minor")).longValue()
                + ((Number) from.get("overdraft_minor")).longValue();
        if (available < request.amountMinor()) {
            throw new InsufficientFundsException(request.fromAccountId(),
                    ((Number) from.get("balance_minor")).longValue(), request.amountMinor());
        }

        UUID transferId = UUID.randomUUID();
        jdbc.update("""
                insert into transfers (id, from_account_id, to_account_id, amount_minor, currency, status)
                values (?, ?, ?, ?, ?, 'INITIATED')
                """, transferId, request.fromAccountId(), request.toAccountId(), request.amountMinor(), currency);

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
                """, request.amountMinor(), request.fromAccountId(), request.amountMinor());
        if (debited != 1) {
            throw new InsufficientFundsException(request.fromAccountId(),
                    ((Number) from.get("balance_minor")).longValue(), request.amountMinor());
        }
        long fromBalanceAfter = balanceOf(request.fromAccountId());
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, ?, ?, ?, ?)
                """, transferId, request.fromAccountId(), EntryDirection.DEBIT.name(),
                request.amountMinor(), currency, fromBalanceAfter);
        transition(transferId, TransferStatus.INITIATED, TransferStatus.DEBITED);

        // Seam for the crash test: the transaction is now open with the debit written and the
        // credit not yet. A no-op bean is registered in production.
        crashHooks.ifAvailable(hook -> hook.betweenLegs(transferId));

        jdbc.update("""
                update accounts set balance_minor = balance_minor + ?
                 where id = ?
                """, request.amountMinor(), request.toAccountId());
        long toBalanceAfter = balanceOf(request.toAccountId());
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, ?, ?, ?, ?)
                """, transferId, request.toAccountId(), EntryDirection.CREDIT.name(),
                request.amountMinor(), currency, toBalanceAfter);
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
