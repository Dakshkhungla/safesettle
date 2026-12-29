package dev.daksh.safesettle.demo;

/** Thrown when a visitor presses the button while a run is already in flight, or too soon after one. */
public class DemoBusyException extends RuntimeException {

    private final String code;
    private final String runId;

    public DemoBusyException(String code, String message, String runId) {
        super(message);
        this.code = code;
        this.runId = runId;
    }

    public String code() {
        return code;
    }

    public String runId() {
        return runId;
    }
}
