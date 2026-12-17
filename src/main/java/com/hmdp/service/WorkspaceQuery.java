package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.mapper.InviteStore;
import com.hmdp.utils.InviteRedisKeys;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** Paginated read models. Admission and code disclosure remain with the existing services. */
@Service
public class WorkspaceQuery {
    private static final int PAGE_SIZE = 12;
    private final InviteStore store;
    private final StringRedisTemplate redis;

    public WorkspaceQuery(InviteStore store, StringRedisTemplate redis) {
        this.store = store;
        this.redis = redis;
    }

    private long offset(int page) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "页码无效");
        return (page - 1L) * PAGE_SIZE;
    }

    public Result catalog(long user, int page, String search, Long batchId) {
        if (search.length() > 100)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "搜索词过长");
        String from =
                " FROM issue_batch b JOIN invite_app a ON a.id=b.app_id WHERE b.status='PUBLISHED'"
                        + " AND (LOCATE(?,a.name)>0 OR LOCATE(?,b.name)>0) AND (? IS NULL OR b.id=?)";
        List<Map<String, Object>> rows =
                store.jdbc()
                        .queryForList(
                                "SELECT b.id,b.app_id AS appId,a.name AS appName,b.name,b.total,b.activation_seconds AS activationSeconds,"
                                        + "CAST(UNIX_TIMESTAMP(b.opens_at)*1000 AS SIGNED) AS opensMs,"
                                        + "CAST(UNIX_TIMESTAMP(b.closes_at)*1000 AS SIGNED) AS closesMs"
                                        + from
                                        + " ORDER BY b.id DESC LIMIT ? OFFSET ?",
                                search,
                                search,
                                batchId,
                                batchId,
                                PAGE_SIZE,
                                offset(page));
        addAdmissionSnapshot(rows, user);
        Long count =
                store.jdbc()
                        .queryForObject(
                                "SELECT COUNT(*)" + from,
                                Long.class,
                                search,
                                search,
                                batchId,
                                batchId);
        return Result.ok(rows, count);
    }

    private void addAdmissionSnapshot(List<Map<String, Object>> rows, long user) {
        if (rows.isEmpty()) return;
        byte[] userField = Long.toString(user).getBytes(StandardCharsets.UTF_8);
        // All keys use the existing string serializer. Read a page in one Redis round trip.
        List<Object> replies =
                redis.executePipelined(
                        (RedisCallback<Object>)
                                connection -> {
                                    for (Map<String, Object> row : rows) {
                                        long app = ((Number) row.get("appId")).longValue();
                                        long batch = ((Number) row.get("id")).longValue();
                                        connection.get(
                                                InviteRedisKeys.stock(app, batch)
                                                        .getBytes(StandardCharsets.UTF_8));
                                        connection.hGet(
                                                (AsyncClaims.ROOT + "history:" + batch)
                                                        .getBytes(StandardCharsets.UTF_8),
                                                userField);
                                        connection.exists(
                                                InviteRedisKeys.slot(app, user)
                                                        .getBytes(StandardCharsets.UTF_8));
                                    }
                                    return null;
                                });
        int index = 0;
        for (Map<String, Object> row : rows) {
            Object stock = replies.get(index++);
            row.put("remaining", stock == null ? null : Integer.valueOf(stock.toString()));
            row.put("myClaimId", replies.get(index++));
            row.put("occupied", Boolean.TRUE.equals(replies.get(index++)));
        }
    }

    public Result claims(long user, int page) {
        List<Map<String, Object>> rows =
                store.jdbc()
                        .queryForList(
                                "SELECT CAST(c.id AS CHAR) AS claimId,c.app_id AS appId,a.name AS appName,c.batch_id AS batchId,"
                                        + "b.name AS batchName,c.status,p.status AS codeStatus,"
                                        + "TIMESTAMPDIFF(SECOND,'1970-01-01',p.expires_at)*1000 AS expireMs"
                                        + " FROM invite_claim c JOIN issue_batch b ON b.id=c.batch_id JOIN invite_app a ON a.id=c.app_id"
                                        + " LEFT JOIN personal_code p ON p.claim_id=c.id WHERE c.user_id=? ORDER BY c.id DESC LIMIT ? OFFSET ?",
                                user,
                                PAGE_SIZE,
                                offset(page));
        Long total =
                store.jdbc()
                        .queryForObject(
                                "SELECT COUNT(*) FROM invite_claim WHERE user_id=?",
                                Long.class,
                                user);
        return Result.ok(rows, total);
    }
}
