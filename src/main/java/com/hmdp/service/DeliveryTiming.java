package com.hmdp.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

/** Diagnostic only; same-JVM monotonic timestamps, never credentials or message payload. */
@Component
public class DeliveryTiming {
    private static final Logger LOG = LoggerFactory.getLogger(DeliveryTiming.class);

    @Value("${invite.delivery.timing:false}")
    private boolean enabled;

    public void mark(String event, long claim, String phase) {
        if (enabled) LOG.info("P5TIMING {} {} {} {}", event, claim, phase, System.nanoTime());
    }

    public void committed(String event, long claim) {
        if (enabled)
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            mark(event, claim, "accepted");
                        }
                    });
    }
}
