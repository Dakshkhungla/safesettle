package dev.daksh.safesettle.demo;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;

/**
 * One armed crash window.
 *
 * The hook fills in the transfer id and the Postgres backend pid while the money transaction
 * is parked between its two legs; the runner reads them, kills that backend, and counts
 * {@code release} down so the transaction can discover that its connection is gone.
 */
public final class DemoGate {

    final CountDownLatch parked = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    volatile UUID transferId;
    volatile Integer backendPid;
}
