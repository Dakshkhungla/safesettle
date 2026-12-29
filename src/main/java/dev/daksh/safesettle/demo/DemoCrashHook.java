package dev.daksh.safesettle.demo;

import dev.daksh.safesettle.service.CrashHook;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The demo's crash hook. Registered only when {@code ledger.demo.enabled=true}; every other
 * deployment of this service has no CrashHook bean at all, so the seam is a no-op there.
 *
 * It runs on the money transaction's own thread, inside the transaction, so
 * {@code pg_backend_pid()} returns the backend carrying the debit. It then parks until the
 * runner has killed that backend.
 */
@Component
@ConditionalOnProperty(name = "ledger.demo.enabled", havingValue = "true")
public class DemoCrashHook implements CrashHook {

    private static final long RELEASE_TIMEOUT_SECONDS = 30;

    private final DemoSignal signal;
    private final JdbcTemplate jdbc;

    public DemoCrashHook(DemoSignal signal, JdbcTemplate jdbc) {
        this.signal = signal;
        this.jdbc = jdbc;
    }

    @Override
    public void betweenLegs(UUID transferId) {
        DemoGate gate = signal.current();
        if (gate == null) {
            return;
        }
        gate.transferId = transferId;
        // Same thread, same transaction, therefore the same connection: this is the backend
        // that holds the open transaction with the debit already written into it.
        gate.backendPid = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
        gate.parked.countDown();
        try {
            gate.release.await(RELEASE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
