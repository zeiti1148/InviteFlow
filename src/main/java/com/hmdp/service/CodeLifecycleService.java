package com.hmdp.service;

import com.hmdp.entity.InviteClaim;
import com.hmdp.mapper.InviteStore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import javax.annotation.Resource;

/** Durable transitions share the application lock used by admission. */
@Service
public class CodeLifecycleService {
    @Resource
    private ClaimCoordination coordination;
    @Resource
    private InviteStore store;
    @Resource
    private PlatformTransactionManager manager;

    private TransactionTemplate tx() {
        return new RetryingTransaction(manager);
    }

    private InviteClaim lock(long id) {
        InviteClaim c = store.one(InviteClaim.class, "SELECT * FROM invite_claim WHERE id=?", id);
        if (c == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "领取不存在");
        coordination.lock(c.getAppId(), c.getUserId());
        return store.one(InviteClaim.class, "SELECT * FROM invite_claim WHERE id=? FOR UPDATE", id);
    }

    public Object activate(long app, long user, String digest) {
        return tx().execute(
                        t -> {
                            List<Long> ids =
                                    store.jdbc()
                                            .queryForList(
                                                    "SELECT claim_id FROM personal_code WHERE code_digest=?",
                                                    Long.class,
                                                    digest);
                            if (ids.isEmpty())
                                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "邀请码不存在");
                            InviteClaim c = lock(ids.get(0));
                            if (c.getAppId() != app || c.getUserId() != user)
                                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "邀请码不存在");
                            Map<String, Object> code =
                                    store.jdbc()
                                            .queryForMap(
                                                    "SELECT * FROM personal_code WHERE claim_id=? FOR UPDATE",
                                                    c.getId());
                            if ("ACTIVATED".equals(code.get("status")))
                                return qualification(c.getId());
                            if (store.jdbc()
                                            .update(
                                                    "UPDATE personal_code SET status='ACTIVATED',activated_at=UTC_TIMESTAMP(6) WHERE claim_id=? AND status='UNUSED' AND expires_at>UTC_TIMESTAMP(6)",
                                                    c.getId())
                                    != 1)
                                throw new ResponseStatusException(HttpStatus.CONFLICT, "邀请码已失效");
                            store.jdbc()
                                    .update(
                                            "INSERT INTO user_app_qualification(app_id,user_id,claim_id,activated_at) VALUES (?,?,?,UTC_TIMESTAMP(6))",
                                            app,
                                            user,
                                            c.getId());
                            if (store.jdbc()
                                            .update(
                                                    "UPDATE invite_claim SET reservation_state='ACTIVE' WHERE id=? AND reservation_state='RESERVED'",
                                                    c.getId())
                                    != 1) throw new IllegalStateException("Invalid reservation");
                            if (store.jdbc()
                                            .update(
                                                    "UPDATE app_slot SET status='ACTIVE' WHERE claim_id=? AND status='RESERVED'",
                                                    c.getId())
                                    != 1) throw new IllegalStateException("Missing slot");
                            if (store.jdbc()
                                            .update(
                                                    "UPDATE issue_batch SET reserved=reserved-1,activated=activated+1 WHERE id=? AND reserved>0",
                                                    c.getBatchId())
                                    != 1) throw new IllegalStateException("Missing quota");
                            return qualification(c.getId());
                        });
    }

    private Object qualification(long claim) {
        return store.jdbc()
                .queryForMap(
                        "SELECT id,app_id,user_id,claim_id,activated_at FROM user_app_qualification WHERE claim_id=?",
                        claim);
    }

    public boolean expire(long id) {
        return Boolean.TRUE.equals(
                tx().execute(
                                t -> {
                                    InviteClaim c = lock(id);
                                    if (store.jdbc()
                                                    .update(
                                                            "UPDATE personal_code SET status='EXPIRED' WHERE claim_id=? AND status='UNUSED' AND expires_at<=UTC_TIMESTAMP(6)",
                                                            id)
                                            != 1) return false;
                                    if (store.jdbc()
                                                    .update(
                                                            "UPDATE invite_claim SET reservation_state='RELEASED' WHERE id=? AND reservation_state='RESERVED'",
                                                            id)
                                            != 1)
                                        throw new IllegalStateException("Invalid reservation");
                                    if (store.jdbc()
                                                    .update(
                                                            "UPDATE issue_batch SET reserved=reserved-1 WHERE id=? AND reserved>0",
                                                            c.getBatchId())
                                            != 1) throw new IllegalStateException("Missing quota");
                                    store.jdbc()
                                            .update(
                                                    "DELETE FROM app_slot WHERE app_id=? AND user_id=? AND claim_id=? AND status='RESERVED'",
                                                    c.getAppId(),
                                                    c.getUserId(),
                                                    id);
                                    return true;
                                }));
    }

    public Object qualifications(long user) {
        return store.jdbc()
                .queryForList(
                        "SELECT id,app_id,claim_id,activated_at FROM user_app_qualification WHERE user_id=?",
                        user);
    }

    @Resource
    private com.hmdp.utils.CodeCipher cipher;

    public void issue(long id, String reservation, int attempt) {
        tx().execute(
                        t -> {
                            InviteClaim c = lock(id);
                            if (!"PENDING".equals(c.getStatus())
                                    || !"RESERVED".equals(c.getReservationState())
                                    || !c.getReservationId().equals(reservation)
                                    || c.getAttempt() != attempt) return null;
                            if (store.jdbc()
                                            .queryForObject(
                                                    "SELECT COUNT(*) FROM app_slot WHERE claim_id=? AND status='RESERVED'",
                                                    Integer.class,
                                                    id)
                                    != 1) throw new IllegalStateException("Missing reservation");
                            String code = cipher.generate();
                            int duration =
                                    store.jdbc()
                                            .queryForObject(
                                                    "SELECT activation_seconds FROM issue_batch WHERE id=?",
                                                    Integer.class,
                                                    c.getBatchId());
                            store.jdbc()
                                    .update(
                                            "INSERT INTO personal_code(claim_id,code_digest,code_ciphertext,status,issued_at,expires_at) VALUES (?,?,?,'UNUSED',UTC_TIMESTAMP(6),TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)))",
                                            id,
                                            cipher.digest(code),
                                            cipher.encrypt(code),
                                            duration);
                            store.jdbc()
                                    .update(
                                            "UPDATE invite_claim SET status='ISSUED' WHERE id=?",
                                            id);
                            String event = UUID.randomUUID().toString();
                            String payload =
                                    "{\"schemaVersion\":1,\"eventId\":\""
                                            + event
                                            + "\",\"claimId\":"
                                            + id
                                            + ",\"reservationId\":\""
                                            + reservation
                                            + "\",\"attempt\":"
                                            + attempt
                                            + "}";
                            store.jdbc()
                                    .update(
                                            "INSERT INTO invite_outbox(id,aggregate_id,event_type,attempt,payload,status,next_retry_at) VALUES (?,?,'EXPIRY_CHECK',?,?,'NEW',UTC_TIMESTAMP(6))",
                                            event,
                                            id,
                                            attempt,
                                            payload);
                            return null;
                        });
    }

    @Resource
    private AsyncClaims async;

    public Object result(long id, long user) {
        InviteClaim claim =
                store.one(
                        InviteClaim.class,
                        "SELECT * FROM invite_claim WHERE id=? AND user_id=?",
                        id,
                        user);
        if (claim == null) {
            Object pending = async.pending(id, user);
            if (pending != null) return pending;
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "领取不存在");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("claimId", id);
        result.put("appId", claim.getAppId());
        result.put("batchId", claim.getBatchId());
        result.put("status", claim.getStatus());
        String message;
        switch (claim.getStatus()) {
            case "PENDING":
                message = "处理中";
                break;
            case "ISSUED":
                message = "发放成功";
                break;
            case "RETRYABLE":
                message = "等待重试";
                break;
            case "TERMINATED":
                message = "已终止";
                break;
            default:
                message = claim.getStatus();
        }
        result.put("message", message);
        List<Map<String, Object>> codes =
                store.jdbc()
                        .queryForList(
                                "SELECT status,issued_at,expires_at,TIMESTAMPDIFF(MICROSECOND,'1970-01-01',expires_at) DIV 1000 AS expire_ms,"
                                        + "code_ciphertext FROM personal_code WHERE claim_id=?",
                                id);
        if (!codes.isEmpty()) {
            Map<String, Object> code = codes.get(0);
            result.put("codeStatus", code.get("status"));
            result.put("issuedAt", code.get("issued_at"));
            result.put("expireAt", code.get("expires_at"));
            result.put("expireMs", code.get("expire_ms"));
            if (!"EXPIRED".equals(code.get("status")))
                result.put("code", cipher.decrypt((String) code.get("code_ciphertext")));
        }
        return result;
    }

    public void manage(long id, long owner, boolean terminate) {
        tx().execute(
                        t -> {
                            InviteClaim c = lock(id);
                            long actual =
                                    store.jdbc()
                                            .queryForObject(
                                                    "SELECT owner_id FROM invite_app WHERE id=?",
                                                    Long.class,
                                                    c.getAppId());
                            if (actual != owner)
                                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "领取不存在");
                            if (!"PENDING".equals(c.getStatus())) return null;
                            if (!terminate) {
                                if (async.body(id) != null) {
                                    async.consume(async.body(id));
                                    return null;
                                }
                                store.jdbc()
                                        .update(
                                                "UPDATE invite_outbox SET status='NEW',lease_until=NULL,lease_token=NULL,next_retry_at=UTC_TIMESTAMP(6) WHERE aggregate_id=? AND event_type='ISSUE_REQUESTED'",
                                                id);
                                return null;
                            }
                            store.jdbc()
                                    .update(
                                            "UPDATE invite_claim SET status='TERMINATED',reservation_state='RELEASED' WHERE id=?",
                                            id);
                            store.jdbc()
                                    .update(
                                            "UPDATE issue_batch SET reserved=reserved-1 WHERE id=? AND reserved>0",
                                            c.getBatchId());
                            store.jdbc()
                                    .update(
                                            "DELETE FROM app_slot WHERE claim_id=? AND status='RESERVED'",
                                            id);
                            return null;
                        });
    }

    public Object pending(long owner) {
        return store.jdbc()
                .queryForList(
                        "SELECT c.id,c.status,c.updated_at,o.status AS delivery_status,o.retry_count,o.last_error FROM invite_claim c JOIN invite_app a ON a.id=c.app_id LEFT JOIN invite_outbox o ON o.aggregate_id=c.id AND o.event_type='ISSUE_REQUESTED' WHERE a.owner_id=? AND c.status='PENDING'",
                        owner);
    }

    public boolean expireOwned(long id, long owner) {
        return Boolean.TRUE.equals(
                tx().execute(
                                t -> {
                                    InviteClaim c = lock(id);
                                    if (store.jdbc()
                                                    .queryForObject(
                                                            "SELECT owner_id FROM invite_app WHERE id=?",
                                                            Long.class,
                                                            c.getAppId())
                                            != owner)
                                        throw new ResponseStatusException(
                                                HttpStatus.NOT_FOUND, "领取不存在");
                                    return expire(id);
                                }));
    }
}
