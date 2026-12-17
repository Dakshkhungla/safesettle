package dev.daksh.safesettle.events;

import dev.daksh.safesettle.domain.OutboxEvent;
import dev.daksh.safesettle.repo.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Publishes unpublished outbox rows in commit order with FOR UPDATE SKIP LOCKED, then marks
 * them published. At-least-once by construction: a crash between the send and the update
 * means the event goes out again, which is exactly why the consumer dedupes.
 *
 * With the broker down the send throws, nothing is marked, and the rows wait. When it comes
 * back this loop drains them. That is why the event is not sent inside the money transaction.
 */
@Component
@ConditionalOnProperty(name = "ledger.kafka.relay-enabled", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final JdbcTemplate jdbc;
    private final String topic;
    private final int batchSize;

    public OutboxRelay(OutboxEventRepository outbox, KafkaTemplate<String, String> kafka, JdbcTemplate jdbc,
                       @Value("${ledger.kafka.topic:transfer-events}") String topic,
                       @Value("${ledger.outbox.batch-size:100}") int batchSize) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.jdbc = jdbc;
        this.topic = topic;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.relay-interval-ms:2000}")
    @Transactional
    public void publishPending() {
        List<OutboxEvent> pending = outbox.lockUnpublishedBatch(batchSize);
        for (OutboxEvent event : pending) {
            try {
                kafka.send(topic, event.getTransferId().toString(), event.getPayload())
                        .get(5, TimeUnit.SECONDS);
                jdbc.update("update outbox set published_at = now() where id = ?", event.getId());
            } catch (Exception e) {
                log.warn("outbox row {} not published: {}", event.getId(), e.toString());
                return;
            }
        }
    }
}
