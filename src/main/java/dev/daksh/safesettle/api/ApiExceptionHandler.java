package dev.daksh.safesettle.api;

import dev.daksh.safesettle.service.AccountNotFoundException;
import dev.daksh.safesettle.service.AlreadyReversedException;
import dev.daksh.safesettle.service.IdempotencyConflictException;
import dev.daksh.safesettle.service.InsufficientFundsException;
import dev.daksh.safesettle.service.InvalidTransferException;
import dev.daksh.safesettle.service.TransferNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.stream.Collectors;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    @ExceptionHandler(AccountNotFoundException.class)
    public ResponseEntity<ErrorResponse> accountNotFound(AccountNotFoundException e) {
        return error(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(TransferNotFoundException.class)
    public ResponseEntity<ErrorResponse> transferNotFound(TransferNotFoundException e) {
        return error(HttpStatus.NOT_FOUND, "TRANSFER_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ErrorResponse> keyReused(IdempotencyConflictException e) {
        return error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", e.getMessage());
    }

    @ExceptionHandler(AlreadyReversedException.class)
    public ResponseEntity<ErrorResponse> alreadyReversed(AlreadyReversedException e) {
        return error(HttpStatus.CONFLICT, "ALREADY_REVERSED", e.getMessage());
    }

    @ExceptionHandler(InsufficientFundsException.class)
    public ResponseEntity<ErrorResponse> insufficientFunds(InsufficientFundsException e) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS", e.getMessage());
    }

    @ExceptionHandler(InvalidTransferException.class)
    public ResponseEntity<ErrorResponse> invalid(InvalidTransferException e) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> invalidBody(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(field -> field.getField() + " " + field.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", detail);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> unreadableBody(HttpMessageNotReadableException e) {
        return error(HttpStatus.BAD_REQUEST, "MALFORMED_BODY", "request body is not valid JSON for this endpoint");
    }

    /** Postgres unreachable or the transaction died mid-flight: nothing committed, retry is safe. */
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ErrorResponse> unavailable(Exception e) {
        log.warn("UNAVAILABLE cause: {}", e.toString(), e);
        return error(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE",
                "the database did not complete this request; nothing was committed and a retry with the same key is safe");
    }

    private ResponseEntity<ErrorResponse> error(HttpStatus status, String code, String message) {
        String traceId = HexFormat.of().formatHex(randomBytes());
        if (status.is5xxServerError()) {
            log.warn("{} {} traceId={}", code, message, traceId);
        }
        return ResponseEntity.status(status).body(new ErrorResponse(code, message, traceId));
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
