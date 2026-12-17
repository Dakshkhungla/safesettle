package dev.daksh.safesettle.service;

import dev.daksh.safesettle.api.BalanceResponse;
import dev.daksh.safesettle.domain.Account;
import dev.daksh.safesettle.repo.AccountRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

/**
 * The read path. source and cacheAgeMillis travel with the number so a caller can always see
 * whether it read Postgres or a two-second-old cache entry, and how old that entry was.
 */
@Service
public class BalanceService {

    private static final int STAMPEDE_RETRIES = 2;
    private static final long STAMPEDE_BACKOFF_MILLIS = 25;

    private final AccountRepository accounts;
    private final BalanceCache cache;
    private final Counter dbReads;
    private final Counter hits;
    private final Counter misses;

    public BalanceService(AccountRepository accounts, BalanceCache cache, MeterRegistry meters) {
        this.accounts = accounts;
        this.cache = cache;
        this.dbReads = meters.counter("balance.db.reads");
        this.hits = meters.counter("cache.hits");
        this.misses = meters.counter("cache.misses");
    }

    public BalanceResponse balance(Long accountId) {
        if (!cache.enabled()) {
            return fromDatabase(accountId, "DB", 0);
        }

        Optional<BalanceCache.Cached> cached = cache.get(accountId);
        if (cached.isPresent()) {
            hits.increment();
            return fromCache(accountId, cached.get());
        }
        misses.increment();

        boolean loader = cache.tryLock(accountId);
        if (!loader) {
            for (int attempt = 0; attempt < STAMPEDE_RETRIES; attempt++) {
                sleep(STAMPEDE_BACKOFF_MILLIS);
                Optional<BalanceCache.Cached> afterWait = cache.get(accountId);
                if (afterWait.isPresent()) {
                    hits.increment();
                    return fromCache(accountId, afterWait.get());
                }
            }
            // Bounded waiting: after two tries this caller reads Postgres rather than queueing.
            return fromDatabase(accountId, "DB", 0);
        }

        try {
            BalanceResponse fresh = fromDatabase(accountId, "DB", 0);
            cache.put(accountId, fresh.balanceMinor(), fresh.currency());
            return fresh;
        } finally {
            cache.unlock(accountId);
        }
    }

    private BalanceResponse fromCache(Long accountId, BalanceCache.Cached cached) {
        long age = Math.max(0, System.currentTimeMillis() - cached.cachedAtMillis());
        return new BalanceResponse(accountId, cached.balanceMinor(), cached.currency(),
                Instant.now(), "CACHE", age);
    }

    private BalanceResponse fromDatabase(Long accountId, String source, long ageMillis) {
        dbReads.increment();
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
        return new BalanceResponse(account.getId(), account.getBalanceMinor(),
                account.getCurrency().trim(), Instant.now(), source, ageMillis);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
