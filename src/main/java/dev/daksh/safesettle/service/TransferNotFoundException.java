package dev.daksh.safesettle.service;

import java.util.UUID;

public class TransferNotFoundException extends RuntimeException {
    public TransferNotFoundException(UUID transferId) {
        super("No transfer " + transferId);
    }
}
