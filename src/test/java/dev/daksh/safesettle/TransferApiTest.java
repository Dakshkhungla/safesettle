package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TransferApiTest extends IntegrationTestBase {

    @Test
    @DisplayName("a transfer moves money once and settles in the same request")
    void happyPath() {
        ResponseEntity<TransferResponse> response = postTransfer(UUID.randomUUID().toString(),
                ACCOUNT_A, ACCOUNT_B, 25_000, "INR");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("SETTLED");
        assertThat(response.getBody().settledAt()).isNotNull();
        assertThat(response.getBody().replayed()).isFalse();
        assertThat(response.getHeaders().getLocation()).isNotNull();

        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(475_000);
        assertThat(balanceOf(ACCOUNT_B)).isEqualTo(125_000);
        assertThat(ledgerCount()).isEqualTo(2);
        assertThat(count("select count(*) from outbox where published_at is null")).isEqualTo(1);

        Map<String, Object> legs = rows("""
                select direction, amount_minor, balance_after from ledger_entries
                 where transfer_id = ? and direction = 'DEBIT'
                """, response.getBody().id()).get(0);
        assertThat(legs.get("direction")).isEqualTo("DEBIT");
        assertThat(((Number) legs.get("balance_after")).longValue()).isEqualTo(475_000);
    }

    @Test
    @DisplayName("GET returns the transfer that was created")
    void getTransfer() {
        TransferResponse created = postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 1_000, "INR").getBody();
        ResponseEntity<TransferResponse> fetched = rest.getForEntity(
                "/api/v1/transfers/" + created.id(), TransferResponse.class);

        assertThat(fetched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fetched.getBody().id()).isEqualTo(created.id());
        assertThat(fetched.getBody().status()).isEqualTo("SETTLED");
    }

    @Test
    @DisplayName("an unknown transfer id is a 404")
    void unknownTransfer() {
        ResponseEntity<Map> response = rest.getForEntity("/api/v1/transfers/" + UUID.randomUUID(), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code")).isEqualTo("TRANSFER_NOT_FOUND");
    }

    @Test
    @DisplayName("insufficient funds is a 422 and writes nothing at all")
    void insufficientFunds() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> response = postTransferRaw(key, ACCOUNT_B, ACCOUNT_A, 250_000L, "INR");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody().get("code")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(transferCount()).isZero();
        assertThat(ledgerCount()).isZero();
        assertThat(count("select count(*) from idempotency_keys")).isZero();
        assertThat(balanceOf(ACCOUNT_B)).isEqualTo(100_000);
    }

    @Test
    @DisplayName("a key that already committed with a different body is a 409")
    void keyReusedWithDifferentBody() {
        String key = UUID.randomUUID().toString();
        assertThat(postTransfer(key, ACCOUNT_A, ACCOUNT_B, 5_000, "INR").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> conflict = postTransferRaw(key, ACCOUNT_A, ACCOUNT_B, 9_000L, "INR");

        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody().get("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(495_000);
        assertThat(transferCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("same key and same body replays the stored response with replayed=true")
    void replay() {
        String key = UUID.randomUUID().toString();
        TransferResponse first = postTransfer(key, ACCOUNT_A, ACCOUNT_B, 7_500, "INR").getBody();
        ResponseEntity<TransferResponse> second = postTransfer(key, ACCOUNT_A, ACCOUNT_B, 7_500, "INR");

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().id()).isEqualTo(first.id());
        assertThat(second.getBody().replayed()).isTrue();
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(492_500);
        assertThat(transferCount()).isEqualTo(1);
        assertThat(ledgerCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("same account on both sides, a zero amount and a missing key are all 400")
    void badRequests() {
        assertThat(postTransferRaw(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_A, 1_000L, "INR")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postTransferRaw(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 0L, "INR")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postTransferRaw(null, ACCOUNT_A, ACCOUNT_B, 1_000L, "INR")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("an unknown account on either side is a 404 and writes nothing")
    void unknownAccount() {
        ResponseEntity<Map> response = postTransferRaw(UUID.randomUUID().toString(), 999L, ACCOUNT_B, 1_000L, "INR");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code")).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(transferCount()).isZero();
        assertThat(count("select count(*) from idempotency_keys")).isZero();
    }

    @Test
    @DisplayName("balance endpoint reports the stored balance and says where it read it")
    void balanceEndpoint() {
        postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 2_000, "INR");
        ResponseEntity<Map> response = rest.getForEntity("/api/v1/accounts/2/balance", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) response.getBody().get("balanceMinor")).longValue()).isEqualTo(102_000);
        assertThat(response.getBody().get("source")).isEqualTo("DB");
        assertThat(response.getBody().get("currency")).isEqualTo("INR");
    }

    @Test
    @DisplayName("the reconciler reports no drift on a clean database")
    void reconciliationClean() {
        postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 3_000, "INR");
        ResponseEntity<Map> response = rest.getForEntity("/admin/reconcile", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("healthy")).isEqualTo(true);
        assertThat((java.util.List<?>) response.getBody().get("driftedAccounts")).isEmpty();
    }

    @Test
    @DisplayName("the reconciler names the account after a hand-made drift")
    void reconciliationFindsDrift() {
        postTransfer(UUID.randomUUID().toString(), ACCOUNT_A, ACCOUNT_B, 3_000, "INR");
        jdbc.update("update accounts set balance_minor = balance_minor + 1 where id = ?", ACCOUNT_B);

        ResponseEntity<Map> response = rest.getForEntity("/admin/reconcile", Map.class);

        assertThat(response.getBody().get("healthy")).isEqualTo(false);
        assertThat((java.util.List<?>) response.getBody().get("driftedAccounts")).hasSize(1);

        // Put it back so the invariant check in the base class stays meaningful.
        jdbc.update("update accounts set balance_minor = balance_minor - 1 where id = ?", ACCOUNT_B);
    }
}
