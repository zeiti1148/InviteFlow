package com.hmdp.service;

import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

/** Retry only confirmed rolled-back lock conflicts, never an uncertain connection/commit result. */
public class RetryingTransaction extends TransactionTemplate {
    public RetryingTransaction(PlatformTransactionManager manager) {
        super(manager);
        setIsolationLevel(2);
    }

    @Override
    public <T> T execute(TransactionCallback<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            return super.execute(action);
        for (int attempt = 0; ; attempt++)
            try {
                return super.execute(action);
            } catch (PessimisticLockingFailureException failure) {
                if (attempt == 2) throw failure;
                try {
                    Thread.sleep(10L * (attempt + 1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
    }
}
