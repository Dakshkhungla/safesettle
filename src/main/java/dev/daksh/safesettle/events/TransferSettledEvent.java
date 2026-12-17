package dev.daksh.safesettle.events;

import java.util.UUID;

/** Payload of the transfer-events topic, written to the outbox in the money transaction. */
public record TransferSettledEvent(
        UUID transferId,
        Long fromAccountId,
        Long toAccountId,
        long amountMinor,
        String currency,
        String status,
        String occurredAt) {
}
