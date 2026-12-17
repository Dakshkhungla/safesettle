package dev.daksh.safesettle.service;

import dev.daksh.safesettle.api.TransferRequest;
import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.domain.IdempotencyKey;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Idempotency at the front door.
 *
 * A retry with the same key and the same body is answered from the response stored on the
 * key row, with replayed set to true. The key row commits with the transfer, so there is no
 * in-progress placeholder to clean up, and a key that exists always has a committed transfer.
 */
@Service
public class TransferService {

    private static final int REPLAY_ATTEMPTS = 40;
    private static final int LOCK_ATTEMPTS = 3;
    private static final long REPLAY_BACKOFF_MILLIS = 25;

    private final TransferExecutor executor;
    private final dev.daksh.safesettle.repo.IdempotencyKeyRepository keys;
    private final dev.daksh.safesettle.repo.TransferRepository transfers;
    private final ObjectMapper objectMapper;

    public TransferService(TransferExecutor executor,
                           dev.daksh.safesettle.repo.IdempotencyKeyRepository keys,
                           dev.daksh.safesettle.repo.TransferRepository transfers,
                           ObjectMapper objectMapper) {
        this.executor = executor;
        this.keys = keys;
        this.transfers = transfers;
        this.objectMapper = objectMapper;
    }

    public TransferOutcome create(String idempotencyKey, TransferRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new InvalidTransferException("Idempotency-Key header is required");
        }
        String requestHash = RequestHasher.hash(request);

        Optional<IdempotencyKey> alreadyUsed = keys.findById(idempotencyKey);
        if (alreadyUsed.isPresent()) {
            return replay(alreadyUsed.get(), requestHash);
        }

        try {
            return attempt(idempotencyKey, requestHash,
                    () -> executor.execute(idempotencyKey, requestHash, request));
        } catch (DataIntegrityViolationException e) {
            // A concurrent duplicate won the key. Its transaction may still be committing, so
            // look for the row briefly rather than failing a request that did move money once.
            for (int attempt = 0; attempt < REPLAY_ATTEMPTS; attempt++) {
                Optional<IdempotencyKey> row = keys.findById(idempotencyKey);
                if (row.isPresent()) {
                    return replay(row.get(), requestHash);
                }
                sleep(REPLAY_BACKOFF_MILLIS);
            }
            throw e;
        }
    }

    /**
     * A deadlock or serialisation failure is Postgres telling us to try again, not a bug the
     * client should see. The whole transaction rolled back, so the retry is safe, and the key
     * makes it safe even if the first attempt had actually committed.
     */
    private TransferOutcome attempt(String idempotencyKey, String requestHash,
                                    java.util.function.Supplier<TransferResponse> work) {
        PessimisticLockingFailureException last = null;
        for (int attempt = 1; attempt <= LOCK_ATTEMPTS; attempt++) {
            try {
                return new TransferOutcome(work.get(), 201, false);
            } catch (PessimisticLockingFailureException e) {
                last = e;
                sleep(20L * attempt);
            }
        }
        throw last;
    }

    /** Reversal of a settled transfer: a compensating transfer, never a deleted row. */
    public TransferOutcome reverse(UUID transferId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new InvalidTransferException("Idempotency-Key header is required");
        }
        String requestHash = RequestHasher.hashReverse(transferId);

        Optional<IdempotencyKey> alreadyUsed = keys.findById(idempotencyKey);
        if (alreadyUsed.isPresent()) {
            return replay(alreadyUsed.get(), requestHash);
        }

        try {
            return attempt(idempotencyKey, requestHash,
                    () -> executor.reverse(transferId, idempotencyKey, requestHash));
        } catch (DataIntegrityViolationException e) {
            for (int attempt = 0; attempt < REPLAY_ATTEMPTS; attempt++) {
                Optional<IdempotencyKey> row = keys.findById(idempotencyKey);
                if (row.isPresent()) {
                    return replay(row.get(), requestHash);
                }
                sleep(REPLAY_BACKOFF_MILLIS);
            }
            throw e;
        }
    }

    public TransferResponse get(UUID transferId) {
        return transfers.findById(transferId)
                .map(transfer -> new TransferResponse(
                        transfer.getId(),
                        transfer.getStatus().name(),
                        transfer.getFromAccountId(),
                        transfer.getToAccountId(),
                        transfer.getAmountMinor(),
                        transfer.getCurrency().trim(),
                        transfer.getCreatedAt(),
                        transfer.getSettledAt(),
                        false))
                .orElseThrow(() -> new TransferNotFoundException(transferId));
    }

    private TransferOutcome replay(IdempotencyKey row, String requestHash) {
        if (!row.getRequestHash().equals(requestHash)) {
            throw new IdempotencyConflictException(row.getKey());
        }
        try {
            TransferResponse stored = objectMapper.readValue(row.getResponseBody(), TransferResponse.class);
            TransferResponse replayed = new TransferResponse(stored.id(), stored.status(),
                    stored.fromAccountId(), stored.toAccountId(), stored.amountMinor(), stored.currency(),
                    stored.createdAt(), stored.settledAt(), true);
            return new TransferOutcome(replayed, 200, true);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored response for key " + row.getKey() + " is not readable", e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
