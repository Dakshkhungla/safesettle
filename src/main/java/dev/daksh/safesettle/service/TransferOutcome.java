package dev.daksh.safesettle.service;

import dev.daksh.safesettle.api.TransferResponse;

/** The response body plus the status code it should be sent with, and whether it was replayed. */
public record TransferOutcome(TransferResponse body, int status, boolean replayed) {
}
