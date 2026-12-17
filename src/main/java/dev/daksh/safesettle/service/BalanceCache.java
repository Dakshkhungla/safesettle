package dev.daksh.safesettle.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Cache-aside for balance reads, and nothing else. Every failure path here ends in "read
 * Postgres", never in "return an error": a cache that can take the endpoint down is worse
 * than no cache.
 */
@Component
public class BalanceCache {

    private static final Logger log = LoggerFactory.getLogger(BalanceCache.class);

    public record Cached(long balanceMinor, String currency, long cachedAtMillis) {
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final long ttlMillis;
    private final long jitterMillis;
    private final long lockMillis;
    private final Counter bypass;

    public BalanceCache(StringRedisTemplate redis, ObjectMapper objectMapper, MeterRegistry meters,
                        @Value("${ledger.cache.enabled:true}") boolean enabled,
                        @Value("${ledger.cache.ttl-millis:2000}") long ttlMillis,
                        @Value("${ledger.cache.jitter-millis:500}") long jitterMillis,
                        @Value("${ledger.cache.lock-millis:500}") long lockMillis) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.ttlMillis = ttlMillis;
        this.jitterMillis = jitterMillis;
        this.lockMillis = lockMillis;
        this.bypass = meters.counter("cache.bypass");
    }

    public boolean enabled() {
        return enabled;
    }

    public Optional<Cached> get(Long accountId) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            String raw = redis.opsForValue().get(key(accountId));
            if (raw == null) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(raw, Cached.class));
        } catch (Exception deadOrBroken) {
            bypass.increment();
            log.debug("cache read bypassed for account {}: {}", accountId, deadOrBroken.toString());
            return Optional.empty();
        }
    }

    public void put(Long accountId, long balanceMinor, String currency) {
        if (!enabled) {
            return;
        }
        try {
            Cached value = new Cached(balanceMinor, currency, System.currentTimeMillis());
            // Jitter keeps a batch of keys written together from expiring together.
            long ttl = ttlMillis + ThreadLocalRandom.current().nextLong(jitterMillis + 1);
            redis.opsForValue().set(key(accountId), objectMapper.writeValueAsString(value),
                    Duration.ofMillis(ttl));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise cached balance", e);
        } catch (Exception dead) {
            bypass.increment();
            log.debug("cache write bypassed for account {}: {}", accountId, dead.toString());
        }
    }

    /** Deleted after commit, never written with the new value: a delete can only cause a miss. */
    public void evict(Long accountId) {
        if (!enabled) {
            return;
        }
        try {
            redis.delete(key(accountId));
        } catch (Exception dead) {
            bypass.increment();
            log.debug("cache evict bypassed for account {}: {}", accountId, dead.toString());
        }
    }

    /** One loader per key: the first caller wins the lock, the rest wait briefly and re-read. */
    public boolean tryLock(Long accountId) {
        if (!enabled) {
            return true;
        }
        try {
            Boolean won = redis.opsForValue().setIfAbsent("lock:acct:" + accountId, "1",
                    Duration.ofMillis(lockMillis));
            return Boolean.TRUE.equals(won);
        } catch (Exception dead) {
            bypass.increment();
            return true;
        }
    }

    public void unlock(Long accountId) {
        if (!enabled) {
            return;
        }
        try {
            redis.delete("lock:acct:" + accountId);
        } catch (Exception ignored) {
            // the lock expires on its own
        }
    }

    private String key(Long accountId) {
        return "acct:balance:" + accountId;
    }
}
