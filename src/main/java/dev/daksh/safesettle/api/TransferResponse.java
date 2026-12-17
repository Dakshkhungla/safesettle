package dev.daksh.safesettle.api;

import java.time.Instant;
import java.util.UUID;

public record TransferResponse(
        UUID id,
        String status,
        Long fromAccountId,
        Long toAccountId,
        long amountMinor,
        String currency,
        Instant createdAt,
        Instant settledAt,
        boolean replayed) {
}
