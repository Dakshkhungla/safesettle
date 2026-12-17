package dev.daksh.safesettle.api;

import java.time.Instant;

/**
 * source says where the number came from (DB until the cache lands in weekend three) and
 * cacheAgeMillis how old it was, so a caller can never mistake a cached read for a decision.
 */
public record BalanceResponse(
        Long accountId,
        long balanceMinor,
        String currency,
        Instant asOf,
        String source,
        long cacheAgeMillis) {
}
