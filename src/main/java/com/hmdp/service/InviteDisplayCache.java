package com.hmdp.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.hmdp.config.InviteDisplayProperties;
import com.hmdp.dto.DisplayCacheInvalidated.Resource;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.*;

import javax.annotation.PreDestroy;

@Slf4j
@Service
public class InviteDisplayCache {
    private final InviteDisplayProperties settings;
    private final InviteDisplayQuery query;
    private final DisplayCacheRedis redis;
    private final ObjectMapper json;
    private final Cache<String, LocalEntry> local;
    private final ThreadPoolExecutor loaders;

    public InviteDisplayCache(
            InviteDisplayProperties settings,
            InviteDisplayQuery query,
            DisplayCacheRedis redis,
            ObjectMapper json) {
        this.settings = settings;
        this.query = query;
        this.redis = redis;
        this.json = json;
        local =
                Caffeine.newBuilder()
                        .maximumSize(settings.getLocalSize())
                        .expireAfter(
                                new Expiry<String, LocalEntry>() {
                                    @Override
                                    public long expireAfterCreate(
                                            String key, LocalEntry entry, long now) {
                                        return Math.max(0, entry.getExpiresNanos() - now);
                                    }

                                    @Override
                                    public long expireAfterUpdate(
                                            String key, LocalEntry entry, long now, long duration) {
                                        return expireAfterCreate(key, entry, now);
                                    }

                                    @Override
                                    public long expireAfterRead(
                                            String key, LocalEntry entry, long now, long duration) {
                                        return duration;
                                    }
                                })
                        .build();
        loaders =
                new ThreadPoolExecutor(
                        settings.getWorkers(),
                        settings.getWorkers(),
                        0,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(settings.getQueueSize()),
                        task -> {
                            Thread thread = new Thread(task, "invite-display-load");
                            thread.setDaemon(true);
                            return thread;
                        });
    }

    public JsonNode detail(Resource resource) {
        if (!settings.isEnabled()) throw unavailable();
        if (resource.getId() < 1) throw missing();
        String key = DisplayCacheRedis.key(resource);
        long waitUntil =
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.getColdWaitMs());

        do {
            Entry cached;
            String token = UUID.randomUUID().toString();
            try {
                cached = read(key);
                if (cached == null && redis.acquire(key, token, settings.getLockMs())) {
                    return response(awaitLoad(resource, key, token));
                }
            } catch (DataAccessException e) {
                // Same bounded worker pool protects the origin when Redis cannot arbitrate.
                return response(awaitLoad(resource, key, null));
            }
            if (cached != null) {
                if (cached.getData() != null
                        && cached.getSoftUntil() <= System.currentTimeMillis()) {
                    refresh(resource, key, token);
                }
                if (cached.getHardUntil() > System.currentTimeMillis()) return response(cached);
                continue;
            }
            pause(waitUntil);
        } while (System.nanoTime() < waitUntil);
        throw unavailable();
    }

    public void evictLocal(Resource resource) {
        local.invalidate(DisplayCacheRedis.key(resource));
    }

    public void invalidate(Resource resource) {
        String key = DisplayCacheRedis.key(resource);
        try {
            redis.invalidate(key);
        } finally {
            local.invalidate(key);
        }
    }

    private Entry read(String key) {
        LocalEntry cached = local.getIfPresent(key);
        if (cached != null && cached.getEntry().getHardUntil() > System.currentTimeMillis()) {
            return cached.getEntry();
        }
        // Anchor L1 age at the L2 read, including a response stalled across invalidation.
        long readStart = System.nanoTime();
        String payload = redis.read(key);
        if (payload == null) return null;
        Entry entry;
        try {
            entry = json.readValue(payload, Entry.class);
        } catch (JsonProcessingException e) {
            log.warn("Unreadable invite display cache entry for {}", key);
            return null;
        }
        long now = System.currentTimeMillis();
        if (entry == null || entry.getHardUntil() <= now) return null;
        if (entry.getData() != null && entry.getData().isNull()) entry.setData(null);
        if (entry.getData() == null && !entry.isNotFound()) return null;
        if (entry.getData() != null) {
            long expires =
                    Math.min(
                            readStart + TimeUnit.MILLISECONDS.toNanos(settings.getLocalMs()),
                            System.nanoTime()
                                    + TimeUnit.MILLISECONDS.toNanos(entry.getHardUntil() - now));
            local.put(key, new LocalEntry(entry, expires));
        }
        return entry;
    }

    private Entry awaitLoad(Resource resource, String key, String token) {
        FutureTask<Entry> task = new FutureTask<>(() -> load(resource, key, token));
        try {
            loaders.execute(task);
            return task.get(settings.getLoadWaitMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException e) {
            log.debug("Invite display origin failed for {}", key, e.getCause());
            throw unavailable();
        } catch (TimeoutException | RejectedExecutionException e) {
            throw unavailable();
        } finally {
            if (!task.isDone()) {
                task.cancel(true);
                loaders.remove(task);
            }
            if (token != null) release(key, token);
        }
    }

    private void refresh(Resource resource, String key, String token) {
        try {
            if (!redis.acquire(key, token, settings.getLockMs())) return;
        } catch (DataAccessException e) {
            return;
        }
        long queuedUntil =
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.getLoadWaitMs());
        try {
            loaders.execute(
                    () -> {
                        try {
                            if (System.nanoTime() >= queuedUntil) throw unavailable();
                            load(resource, key, token);
                        } catch (Exception e) {
                            log.debug("Invite display refresh failed for {}", key, e);
                            backoff(key, token);
                        }
                    });
        } catch (RejectedExecutionException e) {
            backoff(key, token);
        }
    }

    private Entry load(Resource resource, String key, String token) throws JsonProcessingException {
        long started = System.currentTimeMillis();
        InviteDisplayQuery.Lookup fetched = query.load(resource);
        JsonNode data = fetched.getData() == null ? null : json.valueToTree(fetched.getData());
        long hardUntil =
                started + (fetched.isMissing() ? settings.getMissingMs() : settings.getHardMs());
        Entry entry =
                new Entry(data, fetched.isMissing(), started + settings.getSoftMs(), hardUntil);
        if (Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= hardUntil)
            throw unavailable();
        if (token != null) {
            String payload =
                    data != null || fetched.isMissing() ? json.writeValueAsString(entry) : "";
            if (!redis.fill(key, token, hardUntil, payload)) throw unavailable();
        }
        // Direct origin responses never fill Caffeine. Only a subsequent valid L2 read may do so.
        return entry;
    }

    private void release(String key, String token) {
        try {
            redis.release(key, token);
        } catch (DataAccessException e) {
            log.debug("Invite display unlock deferred to lease expiry for {}", key);
        }
    }

    private void backoff(String key, String token) {
        try {
            redis.backoff(key, token, settings.getRetryMs());
        } catch (DataAccessException e) {
            log.debug("Invite display retry deferred to lease expiry for {}", key);
        }
    }

    private static JsonNode response(Entry entry) {
        if (entry.getHardUntil() <= System.currentTimeMillis()) throw unavailable();
        if (entry.getData() == null) throw missing();
        return entry.getData();
    }

    private static void pause(long waitUntil) {
        long left = waitUntil - System.nanoTime();
        if (left <= 0) return;
        try {
            TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(20), left));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "详情暂不可用，请稍后重试");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "展示资源不存在");
    }

    @PreDestroy
    public void close() {
        loaders.shutdownNow();
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class Entry {
        private JsonNode data;
        private boolean notFound;
        private long softUntil;
        private long hardUntil;
    }

    @Value
    static class LocalEntry {
        Entry entry;
        long expiresNanos;
    }
}
