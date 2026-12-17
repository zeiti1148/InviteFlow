package com.hmdp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.dto.*;
import com.hmdp.dto.DisplayCacheInvalidated.Kind;
import com.hmdp.entity.*;
import com.hmdp.mapper.InviteStore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import javax.annotation.Resource;

@Service
public class InviteService {
    @Resource
    private DeliveryTiming timing;
    @Resource
    private ClaimCoordination coordination;
    @Resource
    private InviteStore store;
    @Resource
    private PlatformTransactionManager manager;
    @Resource
    private ReservationAdmission admission;
    @Resource
    private ObjectMapper json;
    @Resource
    private InviteDisplayInvalidation displayInvalidation;

    private TransactionTemplate transaction() {
        return new RetryingTransaction(manager);
    }

    private void require(boolean ok, String message) {
        if (!ok) throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private InviteApp own(long app, long user) {
        InviteApp a =
                store.one(InviteApp.class, "SELECT * FROM invite_app WHERE id=? FOR UPDATE", app);
        if (a == null || a.getOwnerId() != user)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "应用不存在");
        return a;
    }

    public Object createApp(long user, String name) {
        require(name != null && !name.trim().isEmpty() && name.length() <= 100, "应用名称无效");
        return transaction()
                .execute(
                        s -> {
                            store.jdbc()
                                    .update(
                                            "INSERT INTO invite_app(owner_id,name) VALUES (?,?)",
                                            user,
                                            name);
                            long app = store.id();
                            displayInvalidation.record(
                                    new DisplayCacheInvalidated.Resource(Kind.APP, app));
                            return store.one(
                                    InviteApp.class, "SELECT * FROM invite_app WHERE id=?", app);
                        });
    }

    public Object apps(long user) {
        return store.jdbc().queryForList("SELECT * FROM invite_app WHERE owner_id=?", user);
    }

    public Object createBatch(long app, long user, BatchRequest r) {
        require(
                r.getName() != null
                        && r.getName().length() <= 100
                        && r.getTotal() != null
                        && r.getTotal() > 0
                        && r.getOpensAt() != null
                        && r.getClosesAt() != null
                        && r.getClosesAt().isAfter(r.getOpensAt())
                        && r.getActivationSeconds() != null
                        && r.getActivationSeconds() > 0,
                "批次配置无效");
        return transaction()
                .execute(
                        s -> {
                            own(app, user);
                            store.jdbc()
                                    .update(
                                            "INSERT INTO issue_batch(app_id,name,total,opens_at,closes_at,activation_seconds,status) VALUES (?,?,?,?,?,?,'DRAFT')",
                                            app,
                                            r.getName(),
                                            r.getTotal(),
                                            r.getOpensAt(),
                                            r.getClosesAt(),
                                            r.getActivationSeconds());
                            long batch = store.id();
                            displayInvalidation.record(
                                    new DisplayCacheInvalidated.Resource(Kind.BATCH, batch));
                            return store.one(
                                    IssueBatch.class,
                                    "SELECT * FROM issue_batch WHERE id=?",
                                    batch);
                        });
    }

    public Object publish(long app, long batch, long user) {
        Object result =
                transaction()
                        .execute(
                                s -> {
                                    own(app, user);
                                    IssueBatch b =
                                            store.one(
                                                    IssueBatch.class,
                                                    "SELECT * FROM issue_batch WHERE id=? AND app_id=? FOR UPDATE",
                                                    batch,
                                                    app);
                                    require(b != null, "批次不存在");
                                    if (store.jdbc()
                                                    .update(
                                                            "UPDATE issue_batch SET status='PUBLISHED' WHERE id=? AND status='DRAFT'",
                                                            batch)
                                            == 1) {
                                        displayInvalidation.record(
                                                new DisplayCacheInvalidated.Resource(
                                                        Kind.BATCH, batch),
                                                new DisplayCacheInvalidated.Resource(
                                                        Kind.APP, app));
                                    }
                                    return store.one(
                                            IssueBatch.class,
                                            "SELECT * FROM issue_batch WHERE id=?",
                                            batch);
                                });
        recovery.warm(app);
        return result;
    }

    public Object batches(long app, long user) {
        return transaction()
                .execute(
                        s -> {
                            own(app, user);
                            return store.jdbc()
                                    .queryForList("SELECT * FROM issue_batch WHERE app_id=?", app);
                        });
    }

    private ClaimView view(InviteClaim c) {
        return new ClaimView(
                c.getId(),
                c.getBatchId(),
                c.getStatus(),
                "PENDING".equals(c.getStatus())
                        ? "处理中"
                        : ("ISSUED".equals(c.getStatus()) ? "已发放" : "已终止"));
    }

    public ClaimView result(long id, long user) {
        InviteClaim c =
                store.one(
                        InviteClaim.class,
                        "SELECT * FROM invite_claim WHERE id=? AND user_id=?",
                        id,
                        user);
        if (c == null) {
            ClaimView pending = async.pending(id, user);
            if (pending != null) return pending;
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "领取记录不存在");
        }
        return view(c);
    }

    @Resource
    private ReservationRecovery recovery;
    @Resource
    private AsyncClaims async;
    @Resource
    private InviteMessaging messaging;

    public ClaimView accept(long batch, long user) {
        ClaimView reserved = async.reserve(batch, user);
        messaging.submitClaim(reserved.getClaimId());
        return reserved;
    }
}
