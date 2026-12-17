package dev.daksh.safesettle.api;

public record ErrorResponse(String code, String message, String traceId) {
}
