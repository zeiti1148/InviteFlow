package com.hmdp.service;

import com.fasterxml.jackson.databind.*;
import com.hmdp.dto.ClaimView;
import com.hmdp.entity.*;
import com.hmdp.mapper.InviteStore;
import com.hmdp.utils.*;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import javax.annotation.Resource;

@Service
public class AsyncClaims {
    public static final String ROOT = "invite:p1:async:",
            RECORDS = ROOT + "records",
            PENDING = ROOT + "pending",
            VERSION = ROOT + "version";
    @Resource
    private StringRedisTemplate redis;
    @Resource
    private ObjectMapper json;
    @Resource
    private InviteStore store;
    @Resource
    private RedisIdWorker ids;
    @Resource
    private ClaimCoordination coordination;
    @Resource
    private PlatformTransactionManager manager;
    @Resource
    private CodeLifecycleService codes;
    private final DefaultRedisScript<List> script = new DefaultRedisScript<>();

    public AsyncClaims() {
        script.setLocation(new ClassPathResource("invite-accept.lua"));
        script.setResultType(List.class);
    }

    public ClaimView reserve(long batch, long user) {
        String meta = redis.opsForValue().get(ROOT + "batch:" + batch);
        if (meta == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "批次尚未预热");
        JsonNode b = parse(meta);
        long app = b.path("app").asLong();
        String id = Long.toString(ids.nextId("invite-claim"));
        Map<String, String> task = new LinkedHashMap<>();
        task.put("claim", id);
        task.put("batch", Long.toString(batch));
        task.put("app", Long.toString(app));
        task.put("user", Long.toString(user));
        task.put("token", UUID.randomUUID().toString());
        task.put("created", Long.toString(System.currentTimeMillis()));
        String body;
        try {
            body = json.writeValueAsString(task);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        List<?> result =
                redis.execute(
                        script,
                        Arrays.asList(
                                ROOT + "batch:" + batch,
                                InviteRedisKeys.stock(app, batch),
                                InviteRedisKeys.slot(app, user),
                                ROOT + "history:" + batch,
                                RECORDS,
                                PENDING,
                                VERSION),
                        Long.toString(user),
                        id,
                        task.get("token"),
                        body,
                        meta);
        if (result == null) throw new IllegalStateException("Unknown Redis result");
        String status = result.get(0).toString();
        if ("OK".equals(status) || "EXISTS".equals(status))
            return new ClaimView(
                    Long.parseLong(result.get(1).toString()), batch, "PENDING", "资格已预占、处理中");
        throw new ResponseStatusException(
                "RETRY".equals(status) ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.CONFLICT,
                status);
    }

    public JsonNode parse(String body) {
        try {
            return json.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String body(long id) {
        Object v = redis.opsForHash().get(RECORDS, Long.toString(id));
        return v == null ? null : v.toString();
    }

    public ClaimView pending(long id, long user) {
        String body = body(id);
        if (body == null) return null;
        JsonNode t = parse(body);
        if (t.path("user").asLong() != user) return null;
        return new ClaimView(id, t.path("batch").asLong(), "PENDING", "资格已预占、处理中");
    }

    public void consume(String body) {
        JsonNode task = parse(body);
        long id = task.path("claim").asLong(),
                app = task.path("app").asLong(),
                batch = task.path("batch").asLong(),
                user = task.path("user").asLong();
        String token = task.path("token").asText();
        if (!body.equals(body(id)))
            throw new IllegalStateException("Reservation evidence missing or mismatched");
        new RetryingTransaction(manager)
                .execute(
                        tx -> {
                            coordination.lock(app, user);
                            InviteClaim prior =
                                    store.one(
                                            InviteClaim.class,
                                            "SELECT * FROM invite_claim WHERE id=? FOR UPDATE",
                                            id);
                            if (prior == null) {
                                IssueBatch b =
                                        store.one(
                                                IssueBatch.class,
                                                "SELECT * FROM issue_batch WHERE id=? FOR UPDATE",
                                                batch);
                                if (b == null || b.getAppId() != app)
                                    throw new IllegalStateException("Batch mismatch");
                                store.jdbc()
                                        .update(
                                                "INSERT INTO invite_claim(id,app_id,batch_id,user_id,status,attempt,reservation_id,reservation_state) VALUES (?,?,?,?,'PENDING',1,?,'RESERVED')",
                                                id,
                                                app,
                                                batch,
                                                user,
                                                token);
                                store.jdbc()
                                        .update(
                                                "INSERT INTO app_slot(app_id,user_id,claim_id,status) VALUES (?,?,?,'RESERVED')",
                                                app,
                                                user,
                                                id);
                                if (store.jdbc()
                                                .update(
                                                        "UPDATE issue_batch SET reserved=reserved+1 WHERE id=? AND reserved+activated<total",
                                                        batch)
                                        != 1) throw new IllegalStateException("Quota conflict");
                            } else if (prior.getAppId() != app
                                    || prior.getBatchId() != batch
                                    || prior.getUserId() != user
                                    || !token.equals(prior.getReservationId()))
                                throw new IllegalStateException("Claim mismatch");
                            codes.issue(id, token, 1);
                            return null;
                        });
    }
}
