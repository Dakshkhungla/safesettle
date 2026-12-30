package dev.daksh.safesettle.demo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One press of the button: its steps in order, each with the offset from the run's start. */
public final class DemoRun {

    public record Step(int n, long atMillis, String kind, String title, String detail, Map<String, Object> data) {
    }

    public final String id = UUID.randomUUID().toString();
    public final String mode;
    public final long startedAt = System.currentTimeMillis();

    public volatile long finishedAt;
    public volatile String status = "running";
    public volatile String verdict;

    private final List<Step> steps = Collections.synchronizedList(new ArrayList<>());
    private int seq;

    public DemoRun(String mode) {
        this.mode = mode;
    }

    public void step(String kind, String title, String detail, Map<String, Object> data) {
        int n;
        long at;
        synchronized (steps) {
            at = System.currentTimeMillis() - startedAt;
            n = ++seq;
            steps.add(new Step(n, at, kind, title, detail, data == null ? Map.of() : data));
        }
    }

    public List<Step> steps() {
        synchronized (steps) {
            return List.copyOf(steps);
        }
    }
}
