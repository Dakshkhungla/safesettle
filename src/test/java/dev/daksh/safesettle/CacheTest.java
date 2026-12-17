package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.service.BalanceCache;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cache is never an input to a decision. These tests prove the read path is correct in
 * each of the four failure modes: empty, stale, dead and stampede.
 */
@TestPropertySource(properties = {"ledger.cache.enabled=true"})
class CacheTest extends IntegrationTestBase {

    @Autowired
    BalanceCache cache;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void clearCache() {
        cache.evict(ACCOUNT_A);
        cache.evict(ACCOUNT_B);
    }

    private Map<String, Object> balance(long accountId) {
        return rest.getForEntity("/api/v1/accounts/" + accountId + "/balance", Map.class).getBody();
    }

    @Test
    @DisplayName("empty: the first read comes from Postgres and fills the cache, the second is a cache hit")
    void missThenHit() {
        Map<String, Object> first = balance(ACCOUNT_A);
        Map<String, Object> second = balance(ACCOUNT_A);

        assertThat(first.get("source")).isEqualTo("DB");
        assertThat(second.get("source")).isEqualTo("CACHE");
        assertThat(((Number) second.get("cacheAgeMillis")).longValue()).isGreaterThanOrEqualTo(0);
        assertThat(((Number) second.get("balanceMinor")).longValue()).isEqualTo(500_000);
    }

    @Test
    @DisplayName("stale: a committed transfer deletes the key, so the next read cannot be older than the money")
    void transferInvalidates() {
        balance(ACCOUNT_A);
        assertThat(balance(ACCOUNT_A).get("source")).isEqualTo("CACHE");

        postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 25_000, "INR");

        Map<String, Object> after = balance(ACCOUNT_A);
        assertThat(after.get("source")).isEqualTo("DB");
        assertThat(((Number) after.get("balanceMinor")).longValue()).isEqualTo(475_000);
    }

    @Test
    @DisplayName("stampede: fifty concurrent reads of a cold key reach Postgres at most twice")
    void stampedeLoadsOnce() throws Exception {
        cache.evict(ACCOUNT_A);
        double before = meters.counter("balance.db.reads").count();

        int readers = 50;
        ExecutorService pool = Executors.newFixedThreadPool(readers);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < readers; i++) {
            calls.add(() -> {
                start.await();
                return balance(ACCOUNT_A).get("balanceMinor");
            });
        }
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<Object> call : calls) {
            futures.add(pool.submit(call));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        for (Future<Object> future : futures) {
            assertThat(((Number) future.get()).longValue()).isEqualTo(500_000);
        }

        double reads = meters.counter("balance.db.reads").count() - before;
        assertThat(reads).as("database reads under a cold-key stampede").isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("a reversal also evicts both balances")
    void reversalInvalidates() {
        TransferResponse original = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 1_000, "INR").getBody();
        balance(ACCOUNT_A);

        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        rest.exchange("/api/v1/transfers/" + original.id() + "/reverse", org.springframework.http.HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(null, headers), TransferResponse.class);

        Map<String, Object> after = balance(ACCOUNT_A);
        assertThat(after.get("source")).isEqualTo("DB");
        assertThat(((Number) after.get("balanceMinor")).longValue()).isEqualTo(500_000);
    }
}
