package dev.daksh.safesettle.service;

import java.util.UUID;

public class AlreadyReversedException extends RuntimeException {
    public AlreadyReversedException(UUID transferId) {
        super("transfer " + transferId + " is already reversed");
    }
}
