package dev.daksh.safesettle.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Evicts after the transaction commits, never before and never by writing the new value:
 * a delete can only cause a miss, while a write can race a newer value and leave the cache
 * ahead of the database.
 */
@Component
public class BalanceCacheInvalidator {

    private final BalanceCache cache;

    public BalanceCacheInvalidator(BalanceCache cache) {
        this.cache = cache;
    }

    public void evictAfterCommit(Long... accountIds) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(accountIds);
                }
            });
        } else {
            evict(accountIds);
        }
    }

    private void evict(Long... accountIds) {
        for (Long accountId : accountIds) {
            cache.evict(accountId);
        }
    }
}
