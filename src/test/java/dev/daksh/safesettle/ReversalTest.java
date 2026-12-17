package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A reversal is a second transaction, not a deleted row: a compensating transfer with
 * reversal_of set, and the original marked REVERSED. Both stay in the ledger.
 */
class ReversalTest extends IntegrationTestBase {

    private ResponseEntity<TransferResponse> reverse(UUID transferId, String key) {
        HttpHeaders headers = new HttpHeaders();
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return rest.exchange("/api/v1/transfers/" + transferId + "/reverse", HttpMethod.POST,
                new HttpEntity<>(null, headers), TransferResponse.class);
    }

    private ResponseEntity<Map> reverseRaw(UUID transferId, String key) {
        HttpHeaders headers = new HttpHeaders();
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return rest.exchange("/api/v1/transfers/" + transferId + "/reverse", HttpMethod.POST,
                new HttpEntity<>(null, headers), Map.class);
    }

    @Test
    @DisplayName("reversing a settled transfer puts the money back and leaves both transfers in the ledger")
    void reversalRestoresBalances() {
        TransferResponse original = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 25_000, "INR").getBody();
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(475_000);
        assertThat(balanceOf(ACCOUNT_B)).isEqualTo(125_000);

        ResponseEntity<TransferResponse> reversal = reverse(original.id(), UUID.randomUUID().toString());

        assertThat(reversal.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(reversal.getBody().status()).isEqualTo("SETTLED");
        assertThat(reversal.getBody().fromAccountId()).isEqualTo(ACCOUNT_B);
        assertThat(reversal.getBody().toAccountId()).isEqualTo(ACCOUNT_A);
        assertThat(reversal.getBody().amountMinor()).isEqualTo(25_000);

        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(500_000);
        assertThat(balanceOf(ACCOUNT_B)).isEqualTo(100_000);
        assertThat(count("select count(*) from transfers where id = ? and status = 'REVERSED'", original.id()))
                .isEqualTo(1);
        assertThat(count("select count(*) from transfers where reversal_of = ?", original.id())).isEqualTo(1);
        assertThat(ledgerCount()).isEqualTo(4);
        assertThat(count("select count(*) from outbox where published_at is null")).isEqualTo(2);
    }

    @Test
    @DisplayName("reversing twice is a 409 and moves no money the second time")
    void secondReversalIsRefused() {
        TransferResponse original = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 10_000, "INR").getBody();
        assertThat(reverse(original.id(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> second = reverseRaw(original.id(), UUID.randomUUID().toString());

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code")).isEqualTo("ALREADY_REVERSED");
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(500_000);
        assertThat(ledgerCount()).isEqualTo(4);
    }

    @Test
    @DisplayName("a retry of the same reversal key returns the same reversal with replayed=true")
    void reversalReplay() {
        TransferResponse original = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 5_000, "INR").getBody();
        String key = UUID.randomUUID().toString();

        TransferResponse first = reverse(original.id(), key).getBody();
        ResponseEntity<TransferResponse> second = reverse(original.id(), key);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().id()).isEqualTo(first.id());
        assertThat(second.getBody().replayed()).isTrue();
        assertThat(ledgerCount()).isEqualTo(4);
    }

    @Test
    @DisplayName("reversing an unknown transfer is a 404")
    void unknownTransfer() {
        ResponseEntity<Map> response = reverseRaw(UUID.randomUUID(), UUID.randomUUID().toString());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code")).isEqualTo("TRANSFER_NOT_FOUND");
    }

    @Test
    @DisplayName("a reversal needs its own idempotency key")
    void reversalNeedsKey() {
        TransferResponse original = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 1_000, "INR").getBody();
        assertThat(reverseRaw(original.id(), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(499_000);
    }
}
