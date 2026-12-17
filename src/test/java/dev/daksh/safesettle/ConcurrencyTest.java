package dev.daksh.safesettle;

import dev.daksh.safesettle.api.TransferResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two concurrency guarantees, which are the project. Neither is cut for time.
 */
@org.springframework.test.context.TestPropertySource(properties =
        "spring.datasource.hikari.maximum-pool-size=32")
class ConcurrencyTest extends IntegrationTestBase {

    @Test
    @DisplayName("twenty threads with one idempotency key produce one transfer and nineteen replays")
    void sameKeyTwentyTimes() throws Exception {
        String key = UUID.randomUUID().toString();
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<ResponseEntity<TransferResponse>>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            calls.add(() -> {
                start.await();
                return postTransfer(key, ACCOUNT_A, ACCOUNT_B, 25_000, "INR");
            });
        }

        List<Future<ResponseEntity<TransferResponse>>> futures = new ArrayList<>();
        for (Callable<ResponseEntity<TransferResponse>> call : calls) {
            futures.add(pool.submit(call));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        long created = 0;
        long replayed = 0;
        UUID transferId = null;
        for (Future<ResponseEntity<TransferResponse>> future : futures) {
            ResponseEntity<TransferResponse> response = future.get();
            if (transferId == null) {
                transferId = response.getBody().id();
            } else {
                assertThat(response.getBody().id()).isEqualTo(transferId);
            }
            if (response.getStatusCode() == HttpStatus.CREATED) {
                created++;
            } else {
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(response.getBody().replayed()).isTrue();
                replayed++;
            }
        }

        assertThat(created).isEqualTo(1);
        assertThat(replayed).isEqualTo(threads - 1);
        assertThat(transferCount()).isEqualTo(1);
        assertThat(ledgerCount()).isEqualTo(2);
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(475_000);
    }

    @Test
    @DisplayName("twenty concurrent transfers cannot overdraw an account: exactly four of twenty succeed")
    void noDoubleSpend() throws Exception {
        // ACCOUNT_B holds 100000, each transfer is 25000, so four can succeed and sixteen must not.
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<ResponseEntity<TransferResponse>>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            calls.add(() -> {
                start.await();
                return postTransfer(UUID.randomUUID().toString(), ACCOUNT_B, ACCOUNT_A, 25_000, "INR");
            });
        }

        List<Future<ResponseEntity<TransferResponse>>> futures = new ArrayList<>();
        for (Callable<ResponseEntity<TransferResponse>> call : calls) {
            futures.add(pool.submit(call));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        long settled = 0;
        long refused = 0;
        for (Future<ResponseEntity<TransferResponse>> future : futures) {
            HttpStatus status = HttpStatus.valueOf(future.get().getStatusCode().value());
            if (status == HttpStatus.CREATED) {
                settled++;
            } else if (status == HttpStatus.UNPROCESSABLE_ENTITY) {
                refused++;
            } else {
                throw new AssertionError("unexpected status " + status);
            }
        }

        assertThat(settled).isEqualTo(4);
        assertThat(refused).isEqualTo(16);
        assertThat(balanceOf(ACCOUNT_B)).isZero();
        assertThat(balanceOf(ACCOUNT_A)).isEqualTo(600_000);
        assertThat(transferCount()).isEqualTo(4);
        assertThat(ledgerCount()).isEqualTo(8);
    }

    @Test
    @DisplayName("transfers in both directions at once do not deadlock and leave the ledger balanced")
    void bothDirections() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            boolean forwards = i % 2 == 0;
            calls.add(() -> {
                start.await();
                return postTransfer(UUID.randomUUID().toString(),
                        forwards ? ACCOUNT_A : ACCOUNT_B,
                        forwards ? ACCOUNT_B : ACCOUNT_A,
                        1_000, "INR").getStatusCode().value();
            });
        }

        List<Future<Integer>> futures = new ArrayList<>();
        for (Callable<Integer> call : calls) {
            futures.add(pool.submit(call));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        long settled = 0;
        for (Future<Integer> future : futures) {
            int status = future.get();
            assertThat(status).isIn(201, 422);
            if (status == 201) {
                settled++;
            }
        }

        assertThat(settled).isGreaterThan(0);
        assertThat(balanceOf(ACCOUNT_A) + balanceOf(ACCOUNT_B)).isEqualTo(600_000);
    }
}
