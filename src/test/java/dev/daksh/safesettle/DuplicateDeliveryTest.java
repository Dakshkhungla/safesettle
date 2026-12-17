package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import dev.daksh.safesettle.events.StatementProjector;
import dev.daksh.safesettle.events.TransferSettledEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kafka delivers at least once, so the consumer will see the same event twice. The cheapest
 * honest test is to call the listener twice with the same payload: that is exactly what a
 * redelivery does, with no broker and no flakiness.
 */
class DuplicateDeliveryTest extends IntegrationTestBase {

    @Autowired
    StatementProjector projector;

    @Test
    @DisplayName("the same event delivered twice writes two statement rows, not four")
    void duplicateDeliveryIsIdempotent() {
        TransferResponse transfer = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 25_000, "INR").getBody();

        Map<String, Object> outboxRow = rows("select payload::text as payload from outbox").get(0);
        TransferSettledEvent event = new TransferSettledEvent(transfer.id(), ACCOUNT_A, ACCOUNT_B,
                25_000, "INR", "SETTLED", java.time.Instant.now().toString());

        int first = projector.project(event);
        int second = projector.project(event);

        assertThat(first).isEqualTo(2);
        assertThat(second).isZero();
        assertThat(count("select count(*) from statement_entries where transfer_id = ?", transfer.id())).isEqualTo(2);
        assertThat(count("select count(*) from ledger_entries where transfer_id = ?", transfer.id())).isEqualTo(2);
        assertThat(outboxRow.get("payload")).asString().contains(transfer.id().toString());
    }

    @Test
    @DisplayName("the raw JSON listener path is idempotent too")
    void duplicateDeliveryThroughListener() {
        TransferResponse transfer = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 1_500, "INR").getBody();
        String payload = (String) rows("select payload::text as payload from outbox").get(0).get("payload");

        projector.onTransferSettled(payload);
        projector.onTransferSettled(payload);

        assertThat(count("select count(*) from statement_entries where transfer_id = ?", transfer.id())).isEqualTo(2);
    }
}
