package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.service.CrashHook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The centrepiece: kill Postgres between the debit and the credit, then prove nothing survived.
 *
 * The window has to be reachable or the test proves nothing, so a test-only CrashHook parks the
 * transaction after the DEBIT leg is written and before the CREDIT leg. The test then terminates
 * every backend of this database with pg_terminate_backend, which is as close to pulling the plug
 * as a test gets without a container it can pause.
 */
@Tag("chaos")
@Import(CrashBetweenLegsTest.HookConfig.class)
class CrashBetweenLegsTest extends IntegrationTestBase {

    private static final AtomicReference<CountDownLatch> debitWritten = new AtomicReference<>(new CountDownLatch(1));
    private static final AtomicReference<CountDownLatch> release = new AtomicReference<>(new CountDownLatch(1));
    private static final AtomicReference<Integer> backendPid = new AtomicReference<>();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TestConfiguration
    static class HookConfig {
        @Bean
        CrashHook crashHook(JdbcTemplate jdbc) {
            return transferId -> {
                backendPid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                debitWritten.get().countDown();
                try {
                    release.get().await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
        }
    }

    @BeforeEach
    void resetLatches() {
        debitWritten.set(new CountDownLatch(1));
        release.set(new CountDownLatch(1));
        backendPid.set(null);
    }

    @Test
    @DisplayName("a crash between the debit and the credit leaves no transfer, no ledger row and unchanged balances")
    void crashBetweenLegsLeavesNothingBehind() throws Exception {
        String key = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ResponseEntity<TransferResponse>> call =
                    pool.submit(() -> postTransfer(key, ACCOUNT_A, ACCOUNT_B, 25_000, "INR"));

            assertThat(debitWritten.get().await(15, TimeUnit.SECONDS))
                    .as("the transfer reached the window between the two legs")
                    .isTrue();
            assertThat(backendPid.get()).as("the backend serving the transaction is known").isNotNull();

            // Nothing the transaction wrote is visible to another session: this query runs on a
            // different connection, and it sees no ledger rows at all.
            assertThat(ledgerCount()).isZero();

            terminateEveryBackend();
            release.get().countDown();

            ResponseEntity<TransferResponse> response = call.get(30, TimeUnit.SECONDS);
            assertThat(response.getStatusCode().value())
                    .as("the client got an error it can retry")
                    .isBetween(500, 503);

            awaitDatabase();

            assertThat(transferCount()).isZero();
            assertThat(ledgerCount()).isZero();
            assertThat(count("select count(*) from idempotency_keys where key = ?", key)).isZero();
            assertThat(count("select count(*) from outbox")).isZero();
            assertThat(balanceOf(ACCOUNT_A)).isEqualTo(500_000);
            assertThat(balanceOf(ACCOUNT_B)).isEqualTo(100_000);

            // The retry with the same key is a brand new transfer, and it settles exactly once.
            ResponseEntity<TransferResponse> retried = postTransfer(key, ACCOUNT_A, ACCOUNT_B, 25_000, "INR");
            assertThat(retried.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(transferCount()).isEqualTo(1);
            assertThat(ledgerCount()).isEqualTo(2);
            assertThat(balanceOf(ACCOUNT_A)).isEqualTo(475_000);
            assertThat(balanceOf(ACCOUNT_B)).isEqualTo(125_000);
        } finally {
            release.get().countDown();
            pool.shutdownNow();
        }
    }

    /** Kills every backend of this database except the one running the statement. */
    private void terminateEveryBackend() throws Exception {
        try (Connection connection = DriverManager.getConnection(TestDatabase.url(), TestDatabase.username(),
                TestDatabase.password());
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    select pg_terminate_backend(pid)
                      from pg_stat_activity
                     where datname = current_database()
                       and pid <> pg_backend_pid()
                    """);
        }
    }

    /** Waits for the pool to hand out a working connection again. */
    private void awaitDatabase() throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                jdbcTemplate.queryForObject("select 1", Integer.class);
                return;
            } catch (Exception stillDown) {
                Thread.sleep(200);
            }
        }
        throw new IllegalStateException("database did not come back within 30s");
    }
}
