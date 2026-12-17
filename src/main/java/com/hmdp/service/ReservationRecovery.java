package com.hmdp.service;

import com.fasterxml.jackson.databind.*;
import com.hmdp.mapper.InviteStore;
import com.hmdp.utils.InviteRedisKeys;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

import java.util.*;

import javax.annotation.Resource;

/** Database fence excludes lifecycle writes; Redis version CAS excludes concurrent reservations. */
@Component
public class ReservationRecovery {
    @Resource
    private InviteStore store;
    @Resource
    private PlatformTransactionManager manager;
    @Resource
    private StringRedisTemplate redis;
    @Resource
    private ObjectMapper json;
    private static final DefaultRedisScript<Long> REBUILD =
            new DefaultRedisScript<>(
                    "if (redis.call('GET',KEYS[1]) or '0') ~= ARGV[1] then return 0 end "
                            + "local d=cjson.decode(ARGV[2]); for _,k in ipairs(d.remove) do redis.call('DEL',k) end "
                            + "for k,v in pairs(d.values) do redis.call('SET',k,v) end "
                            + "for k,v in pairs(d.history) do for u,id in pairs(v) do redis.call('HSET',k,u,id) end end "
                            + "for _,id in ipairs(d.done) do redis.call('ZREM',KEYS[2],id) end "
                            + "redis.call('INCR',KEYS[1]); return 1",
                    Long.class);

    @Scheduled(fixedDelayString = "${invite.recovery-ms:5000}")
    public void recover() {
        for (Long app : store.jdbc().queryForList("SELECT id FROM invite_app", Long.class))
            warm(app);
    }

    public void warm(long app) {
        TransactionTemplate tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.execute(
                t -> {
                    store.jdbc()
                            .queryForObject(
                                    "SELECT id FROM invite_app WHERE id=? FOR UPDATE",
                                    Long.class,
                                    app);
                    String version = redis.opsForValue().get(AsyncClaims.VERSION);
                    if (version == null) version = "0";
                    Map<String, String> values = new LinkedHashMap<>();
                    Map<String, Map<String, String>> history = new LinkedHashMap<>();
                    Map<Long, Integer> remaining = new HashMap<>();
                    List<String> done = new ArrayList<>();
                    for (Map<String, Object> b :
                            store.jdbc()
                                    .queryForList(
                                            "SELECT *,CAST(UNIX_TIMESTAMP(opens_at)*1000 AS SIGNED) opens_ms,CAST(UNIX_TIMESTAMP(closes_at)*1000 AS SIGNED) closes_ms FROM issue_batch WHERE app_id=?",
                                            app)) {
                        long batch = ((Number) b.get("id")).longValue();
                        remaining.put(
                                batch,
                                ((Number) b.get("total")).intValue()
                                        - ((Number) b.get("reserved")).intValue()
                                        - ((Number) b.get("activated")).intValue());
                        Map<String, String> meta = new LinkedHashMap<>();
                        meta.put("app", Long.toString(app));
                        meta.put("status", b.get("status").toString());
                        meta.put("opens", b.get("opens_ms").toString());
                        meta.put("closes", b.get("closes_ms").toString());
                        values.put(AsyncClaims.ROOT + "batch:" + batch, encode(meta));
                    }
                    for (Map<String, Object> c :
                            store.jdbc()
                                    .queryForList(
                                            "SELECT * FROM invite_claim WHERE app_id=?", app)) {
                        String id = c.get("id").toString(), user = c.get("user_id").toString();
                        long batch = ((Number) c.get("batch_id")).longValue();
                        history.computeIfAbsent(
                                        AsyncClaims.ROOT + "history:" + batch,
                                        k -> new LinkedHashMap<>())
                                .put(user, id);
                        if (!"PENDING".equals(c.get("status"))) done.add(id);
                    }
                    for (Map<String, Object> c :
                            store.jdbc()
                                    .queryForList(
                                            "SELECT c.user_id,c.reservation_id FROM app_slot s JOIN invite_claim c ON c.id=s.claim_id WHERE s.app_id=?",
                                            app))
                        values.put(
                                InviteRedisKeys.slot(app, ((Number) c.get("user_id")).longValue()),
                                c.get("reservation_id").toString());
                    // Keep every Redis-only reservation, even if the batch has since closed.
                    for (Object raw : redis.opsForHash().values(AsyncClaims.RECORDS)) {
                        JsonNode c = decode(raw.toString());
                        if (c.path("app").asLong() != app) continue;
                        long id = c.path("claim").asLong(),
                                batch = c.path("batch").asLong(),
                                user = c.path("user").asLong();
                        if (store.jdbc()
                                        .queryForObject(
                                                "SELECT COUNT(*) FROM invite_claim WHERE id=?",
                                                Integer.class,
                                                id)
                                > 0) continue;
                        String key = InviteRedisKeys.slot(app, user);
                        if (values.containsKey(key)
                                || !remaining.containsKey(batch)
                                || remaining.get(batch) <= 0)
                            throw new IllegalStateException(
                                    "Reservation reconciliation conflict; retaining evidence");
                        remaining.put(batch, remaining.get(batch) - 1);
                        values.put(key, c.path("token").asText());
                        history.computeIfAbsent(
                                        AsyncClaims.ROOT + "history:" + batch,
                                        k -> new LinkedHashMap<>())
                                .put(Long.toString(user), Long.toString(id));
                    }
                    remaining.forEach(
                            (batch, n) ->
                                    values.put(InviteRedisKeys.stock(app, batch), n.toString()));
                    Set<String> actual = redis.keys(InviteRedisKeys.app(app) + "user:*");
                    List<String> remove = new ArrayList<>();
                    if (actual != null)
                        for (String k : actual) if (!values.containsKey(k)) remove.add(k);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("values", values);
                    data.put("history", history);
                    data.put("remove", remove);
                    data.put("done", done);
                    redis.execute(
                            REBUILD,
                            Arrays.asList(AsyncClaims.VERSION, AsyncClaims.PENDING),
                            version,
                            encode(data));
                    return null;
                });
    }

    private String encode(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode decode(String v) {
        try {
            return json.readTree(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
