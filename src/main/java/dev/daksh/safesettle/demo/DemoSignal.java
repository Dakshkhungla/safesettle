package dev.daksh.safesettle.demo;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the gate for the run that is currently in flight, and nothing otherwise.
 *
 * Production never arms it, so {@code DemoCrashHook} finds no gate and the seam in
 * {@code TransferExecutor} stays a no-op.
 */
@Component
public class DemoSignal {

    private final AtomicReference<DemoGate> armed = new AtomicReference<>();

    public DemoGate arm() {
        DemoGate gate = new DemoGate();
        armed.set(gate);
        return gate;
    }

    public void disarm() {
        DemoGate gate = armed.getAndSet(null);
        if (gate != null) {
            gate.release.countDown();
        }
    }

    DemoGate current() {
        return armed.get();
    }
}
