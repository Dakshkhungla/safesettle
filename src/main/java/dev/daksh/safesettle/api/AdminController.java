package dev.daksh.safesettle.api;

import dev.daksh.safesettle.service.InvariantChecker;
import dev.daksh.safesettle.service.ReconciliationService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/admin")
public class AdminController {

    private final ReconciliationService reconciliation;
    private final InvariantChecker invariants;

    public AdminController(ReconciliationService reconciliation, InvariantChecker invariants) {
        this.reconciliation = reconciliation;
        this.invariants = invariants;
    }

    /** On demand audit. Returns the accounts that drifted with both numbers, and repairs nothing. */
    @GetMapping("/reconcile")
    public Map<String, Object> reconcile() {
        List<Map<String, Object>> drift = reconciliation.driftedAccounts();
        List<String> violations = invariants.violations();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("checkedAt", Instant.now().toString());
        body.put("driftedAccounts", drift);
        body.put("currencyTotals", reconciliation.currencyTotals());
        body.put("invariantViolations", violations);
        body.put("healthy", drift.isEmpty() && violations.isEmpty());
        return body;
    }
}
