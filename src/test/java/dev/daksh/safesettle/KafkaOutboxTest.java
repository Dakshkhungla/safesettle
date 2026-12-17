package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The event path against a real broker: the relay publishes, the consumer projects, and the
 * outbox drains. Kafka is not in the money path, which is what lets the second test stop the
 * broker, move money anyway, and watch the backlog drain when it comes back.
 */
@EmbeddedKafka(partitions = 1, topics = "transfer-events",
        bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@TestPropertySource(properties = {
        "ledger.kafka.relay-enabled=true",
        "ledger.kafka.consumer-enabled=true",
        "ledger.outbox.relay-interval-ms=200",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        "spring.kafka.producer.properties.max.block.ms=2000"
})
class KafkaOutboxTest extends IntegrationTestBase {

    @Autowired
    private org.springframework.kafka.test.EmbeddedKafkaBroker broker;

    private int brokerPort;
    private org.springframework.kafka.test.EmbeddedKafkaZKBroker restarted;

    @Test
    @DisplayName("with the broker up, every settled transfer reaches the consumer and the outbox drains")
    void outboxDrains() {
        for (int i = 0; i < 10; i++) {
            assertThat(postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 100, "INR")
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(count("select count(*) from outbox where published_at is null")).isZero();
            assertThat(count("select count(*) from statement_entries")).isEqualTo(20);
        });
    }

    @Test
    @org.junit.jupiter.api.Tag("chaos")
    @DisplayName("broker down: transfers still commit, the outbox grows, and it drains on recovery")
    void outboxSurvivesBrokerOutage() {
        stopBroker();

        for (int i = 0; i < 20; i++) {
            assertThat(postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 100, "INR")
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }

        // Money moved while the broker was down: every transfer committed with its event,
        // and nothing reached the consumer.
        assertThat(transferCount()).isEqualTo(20);
        assertThat(count("select count(*) from outbox where published_at is null")).isEqualTo(20);
        assertThat(count("select count(*) from statement_entries")).isZero();

        startBroker();

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(count("select count(*) from outbox where published_at is null")).isZero();
            assertThat(count("select count(*) from statement_entries")).isEqualTo(40);
        });
        // The consumer's dedupe key means a redelivery cannot double-post a leg.
        assertThat(count("select count(*) from statement_entries")).isEqualTo(40);
        assertThat(ledgerCount()).isEqualTo(40);
    }

    /**
     * The broker is stopped for real (destroy closes the listener and the log), then a fresh
     * one is started on the same port. Same address, so the producer and the consumer reconnect
     * on their own, which is what makes this an outage test rather than a config change.
     */
    private void stopBroker() {
        String brokers = broker.getBrokersAsString();
        brokerPort = Integer.parseInt(brokers.substring(brokers.lastIndexOf(':') + 1));
        broker.destroy();
    }

    private void startBroker() {
        restarted = new org.springframework.kafka.test.EmbeddedKafkaZKBroker(1, false, "transfer-events")
                .kafkaPorts(brokerPort);
        restarted.afterPropertiesSet();
    }

    @org.junit.jupiter.api.AfterEach
    void stopRestartedBroker() {
        if (restarted != null) {
            restarted.destroy();
            restarted = null;
        }
    }
}
