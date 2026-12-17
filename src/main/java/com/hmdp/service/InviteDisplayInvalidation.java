package com.hmdp.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.config.InviteDisplayProperties;
import com.hmdp.dto.DisplayCacheInvalidated;
import com.hmdp.dto.DisplayCacheInvalidated.Resource;
import com.hmdp.mapper.InviteStore;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;
import java.util.UUID;

@Slf4j
@Service
public class InviteDisplayInvalidation {
    private final InviteDisplayProperties settings;
    private final InviteStore store;
    private final InviteDisplayCache cache;
    private final ObjectMapper json;

    public InviteDisplayInvalidation(
            InviteDisplayProperties settings,
            InviteStore store,
            InviteDisplayCache cache,
            ObjectMapper json) {
        this.settings = settings;
        this.store = store;
        this.cache = cache;
        this.json = json;
    }

    public void record(Resource... resources) {
        if (!settings.isEnabled()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Display invalidation requires the resource write transaction");
        }
        DisplayCacheInvalidated event =
                new DisplayCacheInvalidated(
                        1, UUID.randomUUID().toString(), Arrays.asList(resources));
        String payload;
        try {
            payload = json.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode display invalidation", e);
        }
        store.jdbc()
                .update(
                        "INSERT INTO invite_outbox(id,aggregate_id,event_type,attempt,payload,status,next_retry_at) "
                                + "VALUES (?,NULL,?,1,?,'NEW',UTC_TIMESTAMP(6))",
                        event.getEventId(),
                        DisplayCacheInvalidated.TYPE,
                        payload);
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        event.getResources().forEach(cache::evictLocal);
                        for (Resource resource : event.getResources()) {
                            try {
                                cache.invalidate(resource);
                            } catch (RuntimeException e) {
                                log.warn(
                                        "Immediate display invalidation deferred to outbox {} ({})",
                                        event.getEventId(),
                                        e.getClass().getSimpleName());
                            }
                        }
                    }
                });
    }

    public void consume(DisplayCacheInvalidated event) {
        if (event.getResources() == null
                || event.getResources().isEmpty()
                || event.getResources().size() > 2
                || event.getResources().stream()
                        .anyMatch(r -> r == null || r.getKind() == null || r.getId() < 1)) {
            throw new IllegalArgumentException("Invalid display resource list");
        }
        event.getResources().forEach(cache::invalidate);
    }
}
