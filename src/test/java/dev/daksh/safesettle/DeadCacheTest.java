package dev.daksh.safesettle;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nothing listens on this port, which is the "cache is dead" case. The endpoint must still
 * answer, from Postgres, and it must say so.
 */
@TestPropertySource(properties = {
        "ledger.cache.enabled=true",
        "spring.data.redis.port=6399",
        "spring.data.redis.connect-timeout=200ms",
        "spring.data.redis.timeout=100ms"
})
class DeadCacheTest extends IntegrationTestBase {

    @Autowired
    MeterRegistry meters;

    @Test
    @DisplayName("a dead cache fails open: the balance still comes from Postgres and the bypass counter moves")
    void deadCacheFailsOpen() {
        double before = meters.counter("cache.bypass").count();

        Map<String, Object> balance = rest.getForEntity("/api/v1/accounts/1/balance", Map.class).getBody();

        assertThat(balance.get("source")).isEqualTo("DB");
        assertThat(((Number) balance.get("balanceMinor")).longValue()).isEqualTo(500_000);
        assertThat(meters.counter("cache.bypass").count()).isGreaterThan(before);
    }

    @Test
    @DisplayName("a transfer still settles with a dead cache, and the balance is right afterwards")
    void transfersWorkWithDeadCache() {
        assertThat(postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 5_000, "INR").getStatusCode().value())
                .isEqualTo(201);
        Map<String, Object> balance = rest.getForEntity("/api/v1/accounts/2/balance", Map.class).getBody();
        assertThat(((Number) balance.get("balanceMinor")).longValue()).isEqualTo(105_000);
    }
}
