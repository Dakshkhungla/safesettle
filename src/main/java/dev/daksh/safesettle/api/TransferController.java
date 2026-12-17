package dev.daksh.safesettle.api;

import dev.daksh.safesettle.service.TransferOutcome;
import dev.daksh.safesettle.service.TransferService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    /**
     * 201 when this call created the transfer, 200 when it replayed a key that already
     * committed. A retry can never move money twice.
     */
    @PostMapping
    public ResponseEntity<TransferResponse> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) {
        TransferOutcome outcome = transferService.create(idempotencyKey, request);
        if (outcome.status() == 201) {
            return ResponseEntity.created(URI.create("/api/v1/transfers/" + outcome.body().id()))
                    .body(outcome.body());
        }
        return ResponseEntity.ok(outcome.body());
    }

    /**
     * Reverses a settled transfer with a compensating transfer. 201 on success, 200 on a
     * replay of the same key, 409 when it was already reversed, 404 when it does not exist.
     */
    @PostMapping("/{transferId}/reverse")
    public ResponseEntity<TransferResponse> reverse(
            @PathVariable UUID transferId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        TransferOutcome outcome = transferService.reverse(transferId, idempotencyKey);
        if (outcome.status() == 201) {
            return ResponseEntity.created(URI.create("/api/v1/transfers/" + outcome.body().id()))
                    .body(outcome.body());
        }
        return ResponseEntity.ok(outcome.body());
    }

    @GetMapping("/{transferId}")
    public ResponseEntity<TransferResponse> get(@PathVariable UUID transferId) {
        return ResponseEntity.ok(transferService.get(transferId));
    }
}
