package dev.daksh.safesettle.demo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The public sandbox endpoints. Present only when {@code ledger.demo.enabled=true}; every
 * other deployment of this service has no /demo route at all.
 */
@RestController
@RequestMapping("/demo")
@ConditionalOnProperty(name = "ledger.demo.enabled", havingValue = "true")
public class DemoController {

    private final DemoRunner runner;

    public DemoController(DemoRunner runner) {
        this.runner = runner;
    }

    @PostMapping("/runs")
    public ResponseEntity<Map<String, Object>> start(@RequestBody(required = false) Map<String, Object> body) {
        String mode = body == null || body.get("mode") == null ? "connection" : String.valueOf(body.get("mode"));
        try {
            DemoRun run = runner.start(mode);
            return ResponseEntity.status(201).body(Map.of("id", run.id, "mode", run.mode));
        } catch (DemoBusyException e) {
            Map<String, Object> refusal = new java.util.LinkedHashMap<>();
            refusal.put("error", e.code());
            refusal.put("message", e.getMessage());
            if (e.runId() != null) {
                refusal.put("runId", e.runId());
            }
            return ResponseEntity.status(429).body(refusal);
        }
    }

    @GetMapping("/runs/{id}")
    public ResponseEntity<Map<String, Object>> run(@PathVariable String id) {
        Map<String, Object> snapshot = runner.snapshot(id);
        if (snapshot == null) {
            return ResponseEntity.status(404).body(Map.of("error", "unknown run"));
        }
        return ResponseEntity.ok(snapshot);
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        return runner.state();
    }
}
