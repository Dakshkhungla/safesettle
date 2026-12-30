package dev.daksh.safesettle.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daksh.safesettle.api.TransferRequest;
import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.service.InvariantChecker;
import dev.daksh.safesettle.service.ReconciliationService;
import dev.daksh.safesettle.service.TransferOutcome;
import dev.daksh.safesettle.service.TransferService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The script behind the button.
 *
 * Every step below is a real call: a real transfer through {@code TransferService}, a real
 * audit over a brand-new JDBC connection, a real {@code pg_terminate_backend} or SIGKILL, and
 * a real retry with the same Idempotency-Key. Nothing is replayed from a fixture, and a run
 * that does not hold is recorded as not held.
 *
 * Only active when {@code ledger.demo.enabled=true}.
 */
@Component
@ConditionalOnProperty(name = "ledger.demo.enabled", havingValue = "true")
public class DemoRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoRunner.class);

    static final long AMOUNT_MINOR = 25_000L;         // 250.00 INR per run
    static final long REFILL_BELOW_MINOR = 50_000L;   // refill ACC-1 under 500.00 INR
    static final long REFILL_MINOR = 500_000L;        // 5,000.00 INR per refill

    private static final long MIN_GAP_MILLIS = 8_000L;
    private static final int KEEP_RUNS = 25;
    private static final long PARK_TIMEOUT_SECONDS = 15;
    private static final long RECOVERY_TIMEOUT_MILLIS = 60_000L;

    private final TransferService transfers;
    private final JdbcTemplate jdbc;
    private final ReconciliationService reconciliation;
    private final InvariantChecker invariants;
    private final DemoSignal signal;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<KafkaTemplate<String, String>> kafka;
    private final String topic;
    private final boolean relayEnabled;

    private final String dbUrl;
    private final String dbUser;
    private final String dbPassword;
    private final String pgDataDir;

    private final Map<String, DemoRun> runs = new ConcurrentHashMap<>();
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final ExecutorService moneyThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demo-money");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService scriptThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demo-script");
        t.setDaemon(true);
        return t;
    });

    private volatile long lastStartMillis;
    private volatile boolean tableReady;

    public DemoRunner(TransferService transfers,
                      JdbcTemplate jdbc,
                      ReconciliationService reconciliation,
                      InvariantChecker invariants,
                      DemoSignal signal,
                      ObjectMapper objectMapper,
                      ObjectProvider<KafkaTemplate<String, String>> kafka,
                      @Value("${ledger.kafka.topic:transfer-events}") String topic,
                      @Value("${ledger.kafka.relay-enabled:false}") boolean relayEnabled,
                      @Value("${spring.datasource.url}") String dbUrl,
                      @Value("${spring.datasource.username}") String dbUser,
                      @Value("${spring.datasource.password:}") String dbPassword,
                      @Value("${ledger.demo.pg-data:}") String pgDataDir) {
        this.transfers = transfers;
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
        this.invariants = invariants;
        this.signal = signal;
        this.objectMapper = objectMapper;
        this.kafka = kafka;
        this.topic = topic;
        this.relayEnabled = relayEnabled;
        this.dbUrl = dbUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.pgDataDir = pgDataDir == null ? "" : pgDataDir.trim();
        if (processKillAvailable()) {
            log.info("safesettle demo: SIGKILL mode available, postmaster.pid read from {}", this.pgDataDir);
        }
        log.info("safesettle demo: ENABLED. This build can kill its own database. Never run it against data you care about.");
    }

    public boolean processKillAvailable() {
        return !pgDataDir.isEmpty() && Files.isReadable(Path.of(pgDataDir, "postmaster.pid"));
    }

    // ---------------------------------------------------------------- starting a run

    public DemoRun start(String requestedMode) {
        String mode = "process".equalsIgnoreCase(requestedMode) && processKillAvailable() ? "process" : "connection";
        if (!busy.compareAndSet(false, true)) {
            DemoRun current = currentRun();
            throw new DemoBusyException("busy", "a run is already in flight; watch that one finish", current == null ? null : current.id);
        }
        long now = System.currentTimeMillis();
        if (now - lastStartMillis < MIN_GAP_MILLIS) {
            busy.set(false);
            throw new DemoBusyException("cooldown", "the sandbox takes one run every few seconds; try again in a moment", null);
        }
        lastStartMillis = now;
        DemoRun run = new DemoRun(mode);
        runs.put(run.id, run);
        prune();
        scriptThread.submit(() -> script(run));
        return run;
    }

    private DemoRun currentRun() {
        return runs.values().stream()
                .filter(r -> "running".equals(r.status))
                .max(Comparator.comparingLong(r -> r.startedAt))
                .orElse(null);
    }

    private void prune() {
        if (runs.size() <= KEEP_RUNS) {
            return;
        }
        runs.values().stream()
                .filter(r -> !"running".equals(r.status))
                .sorted(Comparator.comparingLong(r -> r.startedAt))
                .limit(runs.size() - KEEP_RUNS)
                .forEach(r -> runs.remove(r.id));
    }

    // ---------------------------------------------------------------- the script

    private void script(DemoRun run) {
        String key = "demo-" + UUID.randomUUID();
        try {
            ensureTable();
            long acc1 = accountId("ACC-1");
            long acc2 = accountId("ACC-2");
            long world = accountId("WORLD");

            run.step("start", "Run started",
                    "Two toy accounts, one 250.00 INR transfer, and a database that is about to die.",
                    map("mode", run.mode, "idempotencyKey", key));

            long acc1BeforeRefill = balance(acc1);
            if (acc1BeforeRefill < REFILL_BELOW_MINOR) {
                Attempt refill = call("demo-refill-" + UUID.randomUUID(), world, acc1, REFILL_MINOR);
                run.step("topup", "Refilled ACC-1 from the world account",
                        "ACC-1 was down to " + money(acc1BeforeRefill) + ", so the sandbox topped it up. " + refill.summary,
                        map("status", String.valueOf(refill.status)));
            }

            long before1 = balance(acc1);
            long before2 = balance(acc2);
            run.step("before", "Balances before the crash",
                    "ACC-1 " + money(before1) + " · ACC-2 " + money(before2),
                    map("acc1", before1, "acc2", before2));

            DemoGate gate = signal.arm();
            Future<Attempt> inFlight = moneyThread.submit(() -> call(key, acc1, acc2, AMOUNT_MINOR));

            if (!gate.parked.await(PARK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                run.status = "error";
                run.verdict = "The transfer never reached the window between the debit and the credit, so nothing was crashed. No result.";
                run.step("error", "The transfer did not reach the crash window",
                        "It timed out after " + PARK_TIMEOUT_SECONDS + "s. Nothing was killed.", Map.of());
                return;
            }

            UUID transferId = gate.transferId;
            int backendPid = gate.backendPid == null ? -1 : gate.backendPid;
            run.step("debit", "DEBIT written inside an open transaction",
                    "Transfer " + transferId + ": one ledger row exists, uncommitted, on Postgres backend " + backendPid + ".",
                    map("transferId", String.valueOf(transferId), "backendPid", backendPid));

            long visible = separateLong("select count(*) from ledger_entries where transfer_id = ?", transferId);
            run.step("invisible", "A second connection looks for that debit",
                    visible + " rows visible. The transaction is still open, so no other session can see it. A crash now leaves nothing to clean up.",
                    map("visibleRows", visible));

            if ("process".equals(run.mode)) {
                int pid = postmasterPid();
                boolean killed = pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::destroyForcibly).orElse(false);
                run.step("crash", "SIGKILL to the Postgres postmaster (pid " + pid + ")",
                        killed
                                ? "The whole server dies and every backend with it. This is the plug pulled, not a polite shutdown."
                                : "The postmaster was already gone when the signal was sent.",
                        map("pid", pid, "signal", "SIGKILL"));
            } else {
                separateVoid("select pg_terminate_backend(?)", backendPid);
                run.step("crash", "pg_terminate_backend(" + backendPid + ")",
                        "Postgres kills the exact backend carrying the transfer. Every other session is untouched.",
                        map("backendPid", backendPid));
            }

            gate.release.countDown();

            Attempt failed = inFlight.get(40, TimeUnit.SECONDS);
            run.step("failed", "The transfer request came back to the client",
                    failed.summary, map("status", String.valueOf(failed.status)));

            long recoveredAfter = awaitDatabase(RECOVERY_TIMEOUT_MILLIS);
            run.step("recovered", "Postgres is serving again",
                    "Accepting connections " + recoveredAfter + " ms after the kill.",
                    map("recoveredAfterMillis", recoveredAfter));

            Map<String, Object> afterCrash = counts(transferId, key, acc1, acc2);
            boolean nothingLeft = num(afterCrash.get("transfers")) == 0
                    && num(afterCrash.get("ledgerEntries")) == 0
                    && num(afterCrash.get("idempotencyKeys")) == 0
                    && num(afterCrash.get("outbox")) == 0
                    && num(afterCrash.get("acc1")) == before1
                    && num(afterCrash.get("acc2")) == before2;
            run.step(nothingLeft ? "audit" : "audit-bad", "Audit over a brand-new connection",
                    nothingLeft
                            ? "transfers=0 · ledger_entries=0 · idempotency_keys=0 · outbox=0. Both balances exactly where they were. Nothing half-finished survived."
                            : "The audit found something left behind. The numbers below are the evidence.",
                    afterCrash);

            Attempt retry = call(key, acc1, acc2, AMOUNT_MINOR);
            run.step("retry", "The client retries with the same Idempotency-Key",
                    retry.summary, map("status", String.valueOf(retry.status)));

            Map<String, Object> afterRetry = retry.response == null
                    ? Map.of()
                    : counts(retry.response.id(), key, acc1, acc2);
            boolean settledOnce = retry.status != null && retry.status == 201
                    && num(afterRetry.get("transfers")) == 1
                    && num(afterRetry.get("ledgerEntries")) == 2
                    && num(afterRetry.get("acc1")) == before1 - AMOUNT_MINOR
                    && num(afterRetry.get("acc2")) == before2 + AMOUNT_MINOR;
            run.step(settledOnce ? "settled" : "settled-bad", "The retry settled exactly once",
                    settledOnce
                            ? "transfers=1 · ledger_entries=2 · ACC-1 down 250.00 · ACC-2 up 250.00. One transfer, one debit, one credit."
                            : "The retry did not settle exactly once. The numbers below are the evidence.",
                    afterRetry);

            boolean eventLanded = relayEnabled && retry.response != null && brokerSteps(run, retry.response.id());

            List<Map<String, Object>> drift = reconciliation.driftedAccounts();
            List<String> violations = invariants.violations();
            boolean clean = drift.isEmpty() && violations.isEmpty();
            run.step(clean ? "reconcile" : "reconcile-bad", "Reconciler and invariants",
                    clean
                            ? "0 drifted accounts, 0 invariant violations. Stored balances equal their ledger sums, and debits equal credits."
                            : "Drift or invariant violations found after the crash.",
                    map("driftedAccounts", drift.size(), "violations", violations));

            boolean survived = nothingLeft && settledOnce && clean;
            run.status = survived ? "survived" : "lost";
            run.verdict = survived
                    ? "Survived. The database died mid-transfer, nothing half-finished was left behind, and the retry moved the money exactly once."
                    + (eventLanded ? " The event reached the broker once and the consumer projected it once." : "")
                    : "Something did not hold. The steps above say what.";
            run.step(survived ? "verdict" : "verdict-bad", survived ? "Survived" : "Did not survive",
                    run.verdict, Map.of());
            persist(run, survived ? 0 : 1, violations.size());
        } catch (Throwable t) {
            run.status = "error";
            run.verdict = "The run stopped: " + rootMessage(t);
            run.step("error", "The run stopped", rootMessage(t), Map.of());
            log.warn("demo run {} failed", run.id, t);
            try {
                persist(run, 1, 0);
            } catch (Exception ignored) {
                // the database is the thing that just died; the in-memory run still shows what happened
            }
        } finally {
            signal.disarm();
            busy.set(false);
            run.finishedAt = System.currentTimeMillis();
        }
    }

    // ---------------------------------------------------------------- the money calls

    private record Attempt(Integer status, TransferResponse response, String summary) {
    }

    private Attempt call(String key, long from, long to, long amountMinor) {
        try {
            TransferOutcome outcome = transfers.create(key, new TransferRequest(from, to, amountMinor, "INR"));
            TransferResponse body = outcome.body();
            return new Attempt(outcome.status(), body,
                    "HTTP " + outcome.status() + " — transfer " + body.id() + " is " + body.status()
                            + (outcome.replayed() ? ", replayed" : ""));
        } catch (Throwable t) {
            return new Attempt(null, null, "Failed: " + t.getClass().getSimpleName() + " — " + rootMessage(t));
        }
    }


    // ---------------------------------------------------------------- the broker half

    /**
     * Follows the event out of the outbox: published by the relay, projected by the consumer,
     * then delivered a second time on purpose to show the duplicate lands on the primary key
     * and writes nothing. A broker problem is reported, never counted as lost money.
     */
    private boolean brokerSteps(DemoRun run, UUID transferId) {
        try {
            long start = System.currentTimeMillis();
            Timestamp publishedAt = null;
            while (System.currentTimeMillis() - start < 20_000) {
                publishedAt = separateTimestamp("select published_at from outbox where transfer_id = ?", transferId);
                if (publishedAt != null) {
                    break;
                }
                Thread.sleep(200);
            }
            if (publishedAt == null) {
                run.step("outbox-bad", "The outbox row has not reached the broker yet",
                        "Still unpublished after 20s. The row is safe in Postgres and the relay keeps retrying; nothing about the money is affected.",
                        map("topic", topic));
                return false;
            }
            long publishedAfter = System.currentTimeMillis() - start;
            run.step("published", "The outbox row reached Kafka",
                    "Topic " + topic + ", published " + publishedAfter + " ms after the retry settled. The row was written inside the money transaction and the relay published it after commit.",
                    map("topic", topic, "publishedAfterMillis", publishedAfter));

            long statements = 0;
            long statementStart = System.currentTimeMillis();
            while (System.currentTimeMillis() - statementStart < 20_000) {
                statements = separateLong("select count(*) from statement_entries where transfer_id = ?", transferId);
                if (statements >= 2) {
                    break;
                }
                Thread.sleep(200);
            }
            boolean projected = statements == 2;
            run.step(projected ? "projected" : "projected-bad", "The consumer projected the event",
                    projected
                            ? "2 statement rows, one debit and one credit, written by the consumer from the Kafka event."
                            : "Statement rows so far: " + statements + ".",
                    map("statementEntries", statements));

            KafkaTemplate<String, String> template = kafka.getIfAvailable();
            String payload = separateString("select payload::text from outbox where transfer_id = ?", transferId);
            if (template != null && payload != null) {
                template.send(topic, transferId.toString(), payload).get(10, TimeUnit.SECONDS);
                Thread.sleep(2500);
                long afterDuplicate = separateLong("select count(*) from statement_entries where transfer_id = ?", transferId);
                run.step(afterDuplicate == 2 ? "duplicate" : "duplicate-bad", "The same event delivered a second time",
                        afterDuplicate == 2
                                ? "Statement rows still 2. The second delivery hit PRIMARY KEY (transfer_id, account_id) and wrote nothing: at-least-once delivery, exactly-once effect."
                                : "Statement rows changed to " + afterDuplicate + " after the duplicate delivery.",
                        map("statementEntries", afterDuplicate));
            }
            return projected;
        } catch (Throwable t) {
            run.step("outbox-bad", "The broker half did not finish", rootMessage(t), map("topic", topic));
            return false;
        }
    }

    private Timestamp separateTimestamp(String sql, Object arg) throws Exception {
        try (Connection connection = fresh(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, arg);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getTimestamp(1) : null;
            }
        }
    }

    private String separateString(String sql, Object arg) throws Exception {
        try (Connection connection = fresh(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, arg);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // ---------------------------------------------------------------- reading the database

    private Connection fresh() throws Exception {
        return DriverManager.getConnection(dbUrl, dbUser, dbPassword);
    }

    private long separateLong(String sql, Object arg) throws Exception {
        try (Connection connection = fresh(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, arg);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private void separateVoid(String sql, Object arg) throws Exception {
        try (Connection connection = fresh(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, arg);
            statement.execute();
        }
    }

    private long awaitDatabase(long timeoutMillis) throws Exception {
        long start = System.currentTimeMillis();
        Throwable last = null;
        while (System.currentTimeMillis() - start < timeoutMillis) {
            try {
                jdbc.queryForObject("select 1", Integer.class);
                return System.currentTimeMillis() - start;
            } catch (Throwable notYet) {
                last = notYet;
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("the database did not come back within " + timeoutMillis
                + " ms: " + rootMessage(last));
    }

    private Map<String, Object> counts(UUID transferId, String key, long acc1, long acc2) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transfers", separateLong("select count(*) from transfers where id = ?", transferId));
        m.put("ledgerEntries", separateLong("select count(*) from ledger_entries where transfer_id = ?", transferId));
        m.put("idempotencyKeys", separateLong("select count(*) from idempotency_keys where key = ?", key));
        m.put("outbox", separateLong("select count(*) from outbox where transfer_id = ?", transferId));
        m.put("acc1", separateLong("select balance_minor from accounts where id = ?", acc1));
        m.put("acc2", separateLong("select balance_minor from accounts where id = ?", acc2));
        return m;
    }

    private long accountId(String code) {
        Long id = jdbc.queryForObject("select id from accounts where code = ?", Long.class, code);
        return id == null ? -1L : id;
    }

    private long balance(long accountId) {
        Long value = jdbc.queryForObject("select balance_minor from accounts where id = ?", Long.class, accountId);
        return value == null ? 0L : value;
    }

    private int postmasterPid() {
        try {
            List<String> lines = Files.readAllLines(Path.of(pgDataDir, "postmaster.pid"));
            return lines.isEmpty() ? -1 : Integer.parseInt(lines.get(0).trim());
        } catch (Exception e) {
            log.warn("cannot read postmaster.pid from {}: {}", pgDataDir, e.toString());
            return -1;
        }
    }

    // ---------------------------------------------------------------- scoreboard

    private void ensureTable() {
        if (tableReady) {
            return;
        }
        synchronized (this) {
            if (tableReady) {
                return;
            }
            jdbc.execute("""
                    create table if not exists demo_runs (
                      id uuid primary key,
                      started_at timestamptz not null,
                      finished_at timestamptz,
                      mode text not null,
                      outcome text not null,
                      lost_rows int not null default 0,
                      invariant_violations int not null default 0,
                      detail text
                    )
                    """);
            tableReady = true;
        }
    }

    private void persist(DemoRun run, int lostRows, int violations) {
        ensureTable();
        long finished = run.finishedAt == 0 ? System.currentTimeMillis() : run.finishedAt;
        jdbc.update("""
                insert into demo_runs (id, started_at, finished_at, mode, outcome, lost_rows, invariant_violations, detail)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.fromString(run.id),
                Timestamp.from(Instant.ofEpochMilli(run.startedAt)),
                Timestamp.from(Instant.ofEpochMilli(finished)),
                run.mode, run.status, lostRows, violations, run.verdict);
    }

    public Map<String, Object> scoreboard() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            ensureTable();
            Map<String, Object> row = jdbc.queryForMap("""
                    select count(*) as runs,
                           count(*) filter (where outcome = 'survived') as survived,
                           count(*) filter (where outcome <> 'survived') as lost,
                           coalesce(sum(lost_rows), 0) as lost_rows,
                           coalesce(sum(invariant_violations), 0) as invariant_violations,
                           max(finished_at) as last_run_at
                      from demo_runs
                    """);
            m.putAll(row);
        } catch (Exception e) {
            m.put("runs", 0);
            m.put("survived", 0);
            m.put("lost", 0);
            m.put("lost_rows", 0);
            m.put("invariant_violations", 0);
            m.put("note", "the sandbox database is unreachable right now");
        }
        return m;
    }

    // ---------------------------------------------------------------- views

    public Map<String, Object> state() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("demo", map("enabled", true, "processKillAvailable", processKillAvailable(), "sandbox", true));
        try {
            long acc1 = accountId("ACC-1");
            long acc2 = accountId("ACC-2");
            List<Map<String, Object>> accounts = new ArrayList<>();
            accounts.add(map("code", "ACC-1", "balanceMinor", balance(acc1)));
            accounts.add(map("code", "ACC-2", "balanceMinor", balance(acc2)));
            body.put("accounts", accounts);
            body.put("counts", map(
                    "transfers", count("transfers"),
                    "ledgerEntries", count("ledger_entries"),
                    "outbox", count("outbox"),
                    "statementEntries", count("statement_entries")));
            body.put("dbUp", true);
        } catch (Exception e) {
            body.put("accounts", List.of());
            body.put("counts", Map.of());
            body.put("dbUp", false);
        }
        body.put("scoreboard", scoreboard());
        body.put("recent", recent());
        return body;
    }

    private long count(String table) {
        Long value = jdbc.queryForObject("select count(*) from " + table, Long.class);
        return value == null ? 0L : value;
    }

    private List<Map<String, Object>> recent() {
        return runs.values().stream()
                .sorted(Comparator.comparingLong((DemoRun r) -> r.startedAt).reversed())
                .limit(8)
                .map(r -> map("id", r.id, "mode", r.mode, "status", r.status,
                        "startedAt", r.startedAt, "finishedAt", r.finishedAt, "steps", r.steps().size()))
                .toList();
    }

    public Map<String, Object> snapshot(String id) {
        DemoRun run = runs.get(id);
        if (run == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", run.id);
        m.put("mode", run.mode);
        m.put("status", run.status);
        m.put("startedAt", run.startedAt);
        m.put("finishedAt", run.finishedAt);
        m.put("verdict", run.verdict);
        m.put("steps", run.steps());
        return m;
    }

    // ---------------------------------------------------------------- small helpers

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return m;
    }

    private static long num(Object value) {
        return value instanceof Number n ? n.longValue() : -1L;
    }

    private static String money(long minor) {
        return String.format("%,.2f", minor / 100.0);
    }

    private static String rootMessage(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null) {
            return root.getClass().getSimpleName();
        }
        String single = message.replaceAll("\\s+", " ").trim();
        return single.length() > 220 ? single.substring(0, 220) + "…" : single;
    }

    @PreDestroy
    void shutdown() {
        moneyThread.shutdownNow();
        scriptThread.shutdownNow();
    }
}
