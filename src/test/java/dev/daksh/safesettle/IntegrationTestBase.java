package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.service.InvariantChecker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class IntegrationTestBase {

    protected static final long ACCOUNT_A = 1L;
    protected static final long ACCOUNT_B = 2L;
    /** Money only enters through the ledger, so the demo accounts are funded by a transfer from here. */
    protected static final long WORLD_ACCOUNT = 3L;

    @Autowired
    protected TestRestTemplate rest;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected InvariantChecker invariants;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TestDatabase::url);
        registry.add("spring.datasource.username", TestDatabase::username);
        registry.add("spring.datasource.password", TestDatabase::password);
        // Twenty concurrent transfers hold twenty connections while they queue on the account
        // row lock, so the pool has to be at least as large as the concurrency under test.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "32");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
    }

    @BeforeEach
    void resetDatabase() {
        jdbc.execute("""
                truncate table statement_entries, outbox, idempotency_keys, ledger_entries, transfers, accounts
                restart identity cascade
                """);
        jdbc.update("""
                insert into accounts (id, code, currency, balance_minor, overdraft_minor)
                overriding system value
                values (1, 'ACC-1', 'INR', 0, 0),
                       (2, 'ACC-2', 'INR', 0, 0),
                       (3, 'WORLD', 'INR', 0, 1000000000000)
                """);
        fund(ACCOUNT_A, 500_000);
        fund(ACCOUNT_B, 100_000);
        // The funding transfers are fixture, not subject: no test asserts on their outbox rows.
        jdbc.execute("truncate table outbox restart identity");
    }

    /** Opening balances go through the ledger like every other rupee. */
    private void fund(long accountId, long amountMinor) {
        java.util.UUID transferId = java.util.UUID.randomUUID();
        jdbc.update("""
                insert into transfers (id, from_account_id, to_account_id, amount_minor, currency, status, settled_at)
                values (?, ?, ?, ?, 'INR', 'SETTLED', now())
                """, transferId, WORLD_ACCOUNT, accountId, amountMinor);
        jdbc.update("update accounts set balance_minor = balance_minor - ? where id = ?", amountMinor, WORLD_ACCOUNT);
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, 'DEBIT', ?, 'INR', ?)
                """, transferId, WORLD_ACCOUNT, amountMinor, balanceOf(WORLD_ACCOUNT));
        jdbc.update("update accounts set balance_minor = balance_minor + ? where id = ?", amountMinor, accountId);
        jdbc.update("""
                insert into ledger_entries (transfer_id, account_id, direction, amount_minor, currency, balance_after)
                values (?, ?, 'CREDIT', ?, 'INR', ?)
                """, transferId, accountId, amountMinor, balanceOf(accountId));
    }

    /** Transfers the test itself made, excluding the two funding transfers. */
    protected long transferCount() {
        return count("select count(*) from transfers where from_account_id <> ?", WORLD_ACCOUNT);
    }

    protected long ledgerCount() {
        return count("""
                select count(*) from ledger_entries l join transfers t on t.id = l.transfer_id
                 where t.from_account_id <> ?
                """, WORLD_ACCOUNT);
    }

    /** Every test fails on the invariants too, even when its own assertions pass. */
    @AfterEach
    void invariantsHold() {
        assertThat(invariants.violations()).isEmpty();
    }

    protected ResponseEntity<TransferResponse> postTransfer(String idempotencyKey, long from, long to,
                                                            long amountMinor, String currency) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fromAccountId", from);
        body.put("toAccountId", to);
        body.put("amountMinor", amountMinor);
        body.put("currency", currency);
        return rest.exchange("/api/v1/transfers", HttpMethod.POST, new HttpEntity<>(body, headers),
                TransferResponse.class);
    }

    protected ResponseEntity<Map> postTransferRaw(String idempotencyKey, Object from, Object to,
                                                  Object amountMinor, Object currency) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fromAccountId", from);
        body.put("toAccountId", to);
        body.put("amountMinor", amountMinor);
        body.put("currency", currency);
        return rest.exchange("/api/v1/transfers", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    protected long balanceOf(long accountId) {
        Long balance = jdbc.queryForObject("select balance_minor from accounts where id = ?", Long.class, accountId);
        return balance == null ? -1 : balance;
    }

    protected long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    protected List<Map<String, Object>> rows(String sql, Object... args) {
        return jdbc.queryForList(sql, args);
    }
}
