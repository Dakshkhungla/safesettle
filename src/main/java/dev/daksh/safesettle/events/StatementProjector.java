package dev.daksh.safesettle.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * The consumer. Kafka delivers at least once, so this will be called twice for the same
 * event eventually: after a rebalance, a broker restart, or a crash between the write and
 * the offset commit.
 *
 * It is safe because statement_entries has PRIMARY KEY (transfer_id, account_id) and the
 * insert is ON CONFLICT DO NOTHING. The second delivery writes nothing.
 */
@Component
public class StatementProjector {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public StatementProjector(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "${ledger.kafka.topic:transfer-events}",
            groupId = "${spring.kafka.consumer.group-id:ledger-statement-projector}",
            autoStartup = "${ledger.kafka.consumer-enabled:false}")
    public void onTransferSettled(String payload) {
        try {
            project(objectMapper.readValue(payload, TransferSettledEvent.class));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("unreadable transfer event", e);
        }
    }

    /** Returns how many statement rows this call actually inserted: 0 means duplicate delivery. */
    public int project(TransferSettledEvent event) {
        int posted = 0;
        posted += insertLeg(event.transferId(), event.fromAccountId(), "DEBIT", event.amountMinor(), event.currency());
        posted += insertLeg(event.transferId(), event.toAccountId(), "CREDIT", event.amountMinor(), event.currency());
        return posted;
    }

    private int insertLeg(java.util.UUID transferId, Long accountId, String direction,
                          long amountMinor, String currency) {
        return jdbc.update("""
                insert into statement_entries (transfer_id, account_id, direction, amount_minor, booked_at)
                values (?, ?, ?, ?, now())
                on conflict (transfer_id, account_id) do nothing
                """, transferId, accountId, direction, amountMinor);
    }
}
