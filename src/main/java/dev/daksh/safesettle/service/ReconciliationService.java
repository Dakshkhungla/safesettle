package dev.daksh.safesettle.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Compares every account's stored balance with the sum of its ledger legs and the global
 * debit and credit totals. It repairs nothing on purpose: a repair path would hide the bug
 * the job exists to find.
 */
@Service
public class ReconciliationService {

    private final JdbcTemplate jdbc;

    public ReconciliationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> driftedAccounts() {
        return jdbc.queryForList("""
                select a.id as account_id, a.code, a.balance_minor,
                       coalesce(sum(case l.direction when 'CREDIT' then l.amount_minor else -l.amount_minor end), 0) as ledger_sum
                  from accounts a
                  left join ledger_entries l on l.account_id = a.id
                 group by a.id, a.code, a.balance_minor
                having a.balance_minor <> coalesce(sum(case l.direction when 'CREDIT' then l.amount_minor else -l.amount_minor end), 0)
                """);
    }

    public List<Map<String, Object>> currencyTotals() {
        return jdbc.queryForList("""
                select currency,
                       sum(case direction when 'DEBIT' then amount_minor else 0 end) as debits,
                       sum(case direction when 'CREDIT' then amount_minor else 0 end) as credits
                  from ledger_entries
                 group by currency
                 order by currency
                """);
    }
}
