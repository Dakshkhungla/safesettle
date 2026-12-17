package dev.daksh.safesettle.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The correctness rules as SQL, run after every test in the suite and by the reconciler.
 * A rule that lives only in prose is a rule nobody enforces.
 */
@Component
public class InvariantChecker {

    private final JdbcTemplate jdbc;

    public InvariantChecker(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<String> violations() {
        List<String> problems = new ArrayList<>();

        // 1. Debits equal credits, per currency.
        for (Map<String, Object> row : jdbc.queryForList("""
                select currency, sum(case direction when 'DEBIT' then -amount_minor else amount_minor end) as net
                  from ledger_entries
                 group by currency
                having sum(case direction when 'DEBIT' then -amount_minor else amount_minor end) <> 0
                """)) {
            problems.add("currency " + row.get("currency") + " has net ledger movement " + row.get("net"));
        }

        // 2. Stored balance equals the ledger sum.
        for (Map<String, Object> row : jdbc.queryForList("""
                select a.id, a.balance_minor,
                       coalesce(sum(case l.direction when 'CREDIT' then l.amount_minor else -l.amount_minor end), 0) as ledger_sum
                  from accounts a
                  left join ledger_entries l on l.account_id = a.id
                 group by a.id, a.balance_minor
                having a.balance_minor <> coalesce(sum(case l.direction when 'CREDIT' then l.amount_minor else -l.amount_minor end), 0)
                """)) {
            problems.add("account " + row.get("id") + " balance " + row.get("balance_minor")
                    + " disagrees with ledger sum " + row.get("ledger_sum"));
        }

        // 3. Every transfer that has ledger rows has exactly two, one each way.
        for (Map<String, Object> row : jdbc.queryForList("""
                select transfer_id
                  from ledger_entries
                 group by transfer_id
                having count(*) <> 2
                    or count(*) filter (where direction = 'DEBIT') <> 1
                    or count(*) filter (where direction = 'CREDIT') <> 1
                """)) {
            problems.add("transfer " + row.get("transfer_id") + " does not have exactly one debit and one credit leg");
        }

        // 4. No balance below its floor.
        Long belowFloor = jdbc.queryForObject(
                "select count(*) from accounts where balance_minor < -overdraft_minor", Long.class);
        if (belowFloor != null && belowFloor != 0) {
            problems.add(belowFloor + " account(s) below their balance floor");
        }

        // 5. One key, one transfer.
        Long reusedKeys = jdbc.queryForObject("""
                select count(*) from (
                    select key from idempotency_keys group by key having count(*) > 1
                ) t
                """, Long.class);
        if (reusedKeys != null && reusedKeys != 0) {
            problems.add(reusedKeys + " idempotency key(s) used by more than one transfer");
        }

        // 6. Nothing left mid-flight (older than five minutes, so an in-flight test is not a violation).
        for (Map<String, Object> row : jdbc.queryForList("""
                select id, status from transfers
                 where status not in ('SETTLED','FAILED','REVERSED')
                   and created_at < now() - interval '5 minutes'
                """)) {
            problems.add("transfer " + row.get("id") + " stuck in " + row.get("status"));
        }

        return problems;
    }
}
