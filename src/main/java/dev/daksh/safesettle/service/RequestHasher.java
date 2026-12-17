package dev.daksh.safesettle.service;

import dev.daksh.safesettle.api.TransferRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Hash of the canonical request body an idempotency key was first used with. Same key plus
 * same body is a retry and returns the stored response; same key plus a different body is a
 * client bug and gets a 409.
 */
final class RequestHasher {

    private RequestHasher() {
    }

    static String hash(TransferRequest request) {
        String canonical = String.join("|",
                String.valueOf(request.fromAccountId()),
                String.valueOf(request.toAccountId()),
                Long.toString(request.amountMinor()),
                request.currency().toUpperCase(Locale.ROOT));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
