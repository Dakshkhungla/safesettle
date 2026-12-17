package dev.daksh.safesettle.service;

import java.util.UUID;

/**
 * A seam between the debit leg and the credit leg. Production registers nothing; the crash
 * test registers a hook that parks the transaction there so it can kill the database backend
 * mid-transfer and prove nothing half-finished survives.
 */
public interface CrashHook {

    void betweenLegs(UUID transferId);
}
