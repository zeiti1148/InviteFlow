package com.hmdp.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.HmDianPingApplication;
import com.hmdp.dto.DisplayCacheInvalidated.Resource;
import com.hmdp.mapper.InviteStore;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

@EnabledIfEnvironmentVariable(named = "INVITE_DISPLAY_IT", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class InviteDisplayIntegrationTest {
    private static final long LOCAL_MS = 1200;
    private static final long SOFT_MS = 2400;
    private static final long HARD_MS = 12000;
    private static final long MISSING_MS = 3500;
    private static final long RETRY_MS = 600;
    private static final int LOAD_MS = 1700;
    private static final String CACHE_EVENT = "DISPLAY_CACHE_INVALIDATE";
    private static final String OWNER = "display-it-owner";
    private static final String USER = "display-it-user";
    private static final String OTHER = "display-it-other";

    private final RestTemplate http = http();
    private ServletWebServerApplicationContext first;
    private ServletWebServerApplicationContext second;
    private JdbcTemplate db;
    private StringRedisTemplate redis;
    private ObjectMapper json;
    private Probe firstProbe;
    private Probe secondProbe;

    @BeforeAll
    void start() {
        first = app("one");
        second = app("two");
        db = first.getBean(InviteStore.class).jdbc();
        redis = first.getBean(StringRedisTemplate.class);
        json = first.getBean(ObjectMapper.class);
        firstProbe = first.getBean(Probe.class);
        secondProbe = second.getBean(Probe.class);
        Map<String, String> users = new HashMap<>();
        users.put(OWNER, "40");
        users.put(USER, "41");
        users.put(OTHER, "42");
        users.forEach(
                (token, id) ->
                        redis.opsForHash()
                                .putAll(
                                        "invite:p1:login:token:" + token,
                                        Collections.singletonMap("id", id)));
    }

    @AfterAll
    void stop() {
        if (second != null) second.close();
        if (first != null) first.close();
    }

    @Test
    @Order(11)
    void asyncReservation() throws Exception {
        long app = createApp("async claims"),
                batch = createBatch(app, 60, -100, 3600),
                other = createBatch(app, 60, -100, 3600);
        db.update("UPDATE issue_batch SET total=1 WHERE id=?", batch);
        publish(app, batch);
        publish(app, other);
        AsyncClaims a = first.getBean(AsyncClaims.class);
        long id = a.reserve(batch, 41).getClaimId(); // Crash window: deliberately do not send.
        assertEquals(0, number("SELECT COUNT(*) FROM invite_claim WHERE id=?", id));
        assertNotNull(first.getBean(InviteService.class).result(id, 41));
        assertNotNull(first.getBean(CodeLifecycleService.class).result(id, 41));
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> a.reserve(batch, 42));
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> a.reserve(other, 41));
        first.getBean(ReservationRecovery.class).recover();
        assertEquals("0", redis.opsForValue().get(stock(app, batch)));
        assertNotNull(redis.opsForValue().get(slot(app, 41)));
        assertEquals(id, a.reserve(batch, 41).getClaimId());
        redis.opsForZSet().add(AsyncClaims.PENDING, Long.toString(id), 0);
        second.getBean(InviteMessaging.class).reconcileClaims();
        await(
                "reconciled issuance",
                15000,
                () -> number("SELECT COUNT(*) FROM personal_code WHERE claim_id=?", id) == 1);
        String body = a.body(id);
        a.consume(body);
        second.getBean(AsyncClaims.class).consume(body);
        assertEquals(1, number("SELECT reserved FROM issue_batch WHERE id=?", batch));
        assertEquals(1, number("SELECT COUNT(*) FROM personal_code WHERE claim_id=?", id));
        assertEquals(
                0,
                number(
                        "SELECT COUNT(*) FROM invite_outbox WHERE aggregate_id=? AND event_type='ISSUE_REQUESTED'",
                        id));
        db.update(
                "UPDATE personal_code SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE claim_id=?",
                id);
        assertTrue(first.getBean(CodeLifecycleService.class).expire(id));
        first.getBean(ReservationRecovery.class).recover();
        assertEquals("1", redis.opsForValue().get(stock(app, batch)));
        long replacement = a.reserve(other, 41).getClaimId();
        a.consume(a.body(replacement));
        assertFalse(first.getBean(CodeLifecycleService.class).expire(id));
        a.consume(body);
        first.getBean(ReservationRecovery.class).recover();
        assertEquals(
                a.parse(a.body(replacement)).path("token").asText(),
                redis.opsForValue().get(slot(app, 41)));
        String digest =
                db.queryForObject(
                        "SELECT code_digest FROM personal_code WHERE claim_id=?",
                        String.class,
                        replacement);
        first.getBean(CodeLifecycleService.class).activate(app, 41, digest);
        assertFalse(first.getBean(CodeLifecycleService.class).expire(replacement));
        assertEquals(1, number("SELECT activated FROM issue_batch WHERE id=?", other));
        long liveApp = createApp("normal http"), liveBatch = createBatch(liveApp, 60, -100, 3600);
        publish(liveApp, liveBatch);
        ResponseEntity<JsonNode> response =
                call(first, HttpMethod.POST, "/api/batches/" + liveBatch + "/claims", USER, null);
        assertEquals(202, response.getStatusCodeValue());
        await(
                "normal MQ",
                15000,
                () ->
                        number(
                                        "SELECT COUNT(*) FROM personal_code p JOIN invite_claim c ON c.id=p.claim_id WHERE c.batch_id=?",
                                        liveBatch)
                                == 1);
        long raceApp = createApp("race"), raceBatch = createBatch(raceApp, 60, -100, 3600);
        db.update("UPDATE issue_batch SET total=1 WHERE id=?", raceBatch);
        publish(raceApp, raceBatch);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (long user = 40; user <= 42; user++) {
                final long u = user;
                attempts.add(
                        pool.submit(
                                () -> {
                                    try {
                                        a.reserve(raceBatch, u);
                                        return true;
                                    } catch (
                                            org.springframework.web.server.ResponseStatusException
                                                    expected) {
                                        return false;
                                    }
                                }));
            }
            int accepted = 0;
            for (Future<Boolean> attempt : attempts) if (attempt.get()) accepted++;
            assertEquals(1, accepted);
            assertEquals("0", redis.opsForValue().get(stock(raceApp, raceBatch)));
        } finally {
            pool.shutdownNow();
        }
        System.out.println(
                "PASS ASYNC: Redis-only admission, omitted-send reconciliation via real MQ, duplicate delivery, recovery, expiry replay and activation");
    }

    @Test
    @Order(1)
    void visibilityAndCacheTiers() {
        assertEquals(
                401, call(first, HttpMethod.GET, "/api/apps/40", null, null).getStatusCodeValue());
        assertEquals(
                401,
                call(first, HttpMethod.GET, "/api/batches/40", null, null).getStatusCodeValue());

        long nextApp = nextId("invite_app");
        String appKey = key("APP", nextApp);
        String appPath = "/api/apps/" + nextApp;
        assertStatus(404, first, appPath);
        assertEquals(1, firstProbe.loads(appKey));
        assertTrue(entry(appKey).path("notFound").asBoolean());
        long negativeDeadline = entry(appKey).path("hardUntil").asLong();
        assertStatus(404, first, appPath);
        assertEquals(1, firstProbe.loads(appKey));
        assertEquals(negativeDeadline, entry(appKey).path("hardUntil").asLong());
        assertTrue(redis.getExpire(appKey, TimeUnit.MILLISECONDS) <= MISSING_MS);
        assertEquals(nextApp, createApp("cache tiers"));
        assertNull(
                redis.opsForValue().get(appKey),
                "createApp must remove a predictable-ID negative entry");
        assertStatus(404, first, appPath);
        assertNull(
                redis.opsForValue().get(appKey), "unpublished app must not enter negative cache");

        long nextBatch = nextId("issue_batch");
        String batchKey = key("BATCH", nextBatch);
        String batchPath = "/api/batches/" + nextBatch;
        assertStatus(404, first, batchPath);
        assertTrue(entry(batchKey).path("notFound").asBoolean());
        assertEquals(nextBatch, createBatch(nextApp, 60, 3600, 7200));
        assertNull(redis.opsForValue().get(batchKey), "createBatch must remove the negative entry");
        assertStatus(404, first, batchPath);
        assertNull(redis.opsForValue().get(batchKey), "draft must not enter negative cache");
        assertEquals(
                404,
                call(first, HttpMethod.POST, publishPath(nextApp, nextBatch), USER, null)
                        .getStatusCodeValue());
        publish(nextApp, nextBatch);
        long events = countDisplayEvents();
        publish(nextApp, nextBatch);
        assertEquals(events, countDisplayEvents(), "repeated publish has no transition");
        await(
                "publish outbox",
                15000,
                () -> number("SELECT COUNT(*) FROM invite_outbox WHERE status='NEW'") == 0);
        await(
                "publish consumed",
                15000,
                () -> firstProbe.mqSuccesses(batchKey) + secondProbe.mqSuccesses(batchKey) >= 2);

        int dbReads = firstProbe.loads(batchKey);
        fields(
                detail(first, batchPath),
                "id",
                "appId",
                "name",
                "total",
                "opensAt",
                "closesAt",
                "activationSeconds");
        assertEquals(dbReads + 1, firstProbe.loads(batchKey), "cold result queried MySQL");
        int redisReads = firstProbe.reads(batchKey);
        assertStatus(200, first, batchPath);
        assertEquals(
                redisReads + 1, firstProbe.reads(batchKey), "second request filled L1 from Redis");
        assertStatus(200, first, batchPath);
        assertEquals(redisReads + 1, firstProbe.reads(batchKey), "third request hit L1");
        assertEquals(dbReads + 1, firstProbe.loads(batchKey));
        assertStatus(200, second, batchPath);
        assertEquals(1, secondProbe.reads(batchKey));
        assertStatus(200, second, batchPath);
        assertEquals(1, secondProbe.reads(batchKey), "the other instance has its own L1 hit");
        assertEquals(0, secondProbe.loads(batchKey), "second instance used shared Redis");
        System.out.printf(
                "TIERS key=%s coldOrigin=1 secondReadRedis=1 thirdReadRedis=0 thirdOrigin=0 instanceTwoOrigin=%d%n",
                batchKey, secondProbe.loads(batchKey));
        fields(detail(first, appPath), "id", "name");

        long closed = createBatch(nextApp, 60, -7200, -3600);
        publish(nextApp, closed);
        String closedKey = key("BATCH", closed);
        await(
                "closed batch invalidations consumed",
                15000,
                () -> firstProbe.mqSuccesses(closedKey) + secondProbe.mqSuccesses(closedKey) >= 2);
        assertStatus(200, first, "/api/batches/" + closed);
        assertEquals(
                409,
                call(first, HttpMethod.POST, "/api/batches/" + closed + "/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                409,
                call(first, HttpMethod.POST, batchPath + "/claims", USER, null)
                        .getStatusCodeValue());

        long failing = 999001;
        String failingKey = key("BATCH", failing);
        firstProbe.queryFailures.add(failingKey);
        assertStatus(503, first, "/api/batches/" + failing);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(failingKey)));
        firstProbe.queryFailures.remove(failingKey);
        assertStatus(404, first, "/api/batches/" + failing);

        long fallback = 999002;
        String fallbackKey = key("BATCH", fallback);
        firstProbe.redisReadFailures.add(fallbackKey);
        assertStatus(404, first, "/api/batches/" + fallback);
        assertEquals(1, firstProbe.loads(fallbackKey));
        assertFalse(
                Boolean.TRUE.equals(redis.hasKey(fallbackKey)),
                "uncached fallback must not populate either tier");
        firstProbe.redisReadFailures.remove(fallbackKey);
        System.out.println(
                "PASS 1: 401, visibility and DTOs; cold=1 DB load, Redis hit and L1 hit, second instance L2;"
                        + " negative vs hidden/error; create/publish invalidation and guarded Redis fallback");
    }

    @Test
    @Order(2)
    void refreshExpiryAndInvalidationRace() throws Exception {
        long app = createApp("refresh and race");
        long hot = createBatch(app, 60, -100, 3600);
        long queued = createBatch(app, 60, -100, 3600);
        long rejected = createBatch(app, 60, -100, 3600);
        for (long batch : new long[] {hot, queued, rejected}) {
            publish(app, batch);
            String key = key("BATCH", batch);
            await(
                    "setup consumer",
                    15000,
                    () -> firstProbe.mqSuccesses(key) + secondProbe.mqSuccesses(key) >= 2);
        }
        for (long batch : new long[] {hot, queued, rejected})
            assertStatus(200, first, "/api/batches/" + batch);
        String hotKey = key("BATCH", hot);
        String queuedKey = key("BATCH", queued);
        String rejectedKey = key("BATCH", rejected);
        long soft = entry(rejectedKey).path("softUntil").asLong();
        long hard = entry(rejectedKey).path("hardUntil").asLong();
        long hotHard = entry(hotKey).path("hardUntil").asLong();
        sleepUntil(soft - LOCAL_MS / 2);
        assertStatus(200, first, "/api/batches/" + hot);
        int redisReads = firstProbe.reads(hotKey);
        String cachedName = entry(hotKey).path("data").path("name").asText();
        db.update("UPDATE issue_batch SET name='rebuilt detail' WHERE id=?", hot);
        Gate refresh = firstProbe.pauseAfterRead(hotKey);
        sleepUntil(soft + 25);
        assertStatus(200, first, "/api/batches/" + hot);
        assertTrue(refresh.entered.await(2, TimeUnit.SECONDS));
        assertEquals(redisReads, firstProbe.reads(hotKey), "logical stale L1 must trigger rebuild");
        ExecutorService requests = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> hits = new ArrayList<>();
            for (int i = 0; i < 5; i++)
                hits.add(
                        requests.submit(
                                () ->
                                        assertEquals(
                                                cachedName,
                                                detail(first, "/api/batches/" + hot)
                                                        .path("name")
                                                        .asText())));
            for (Future<?> hit : hits) hit.get(3, TimeUnit.SECONDS);
            assertEquals(2, firstProbe.loads(hotKey));
            assertEquals(hotHard, entry(hotKey).path("hardUntil").asLong());

            assertStatus(200, first, "/api/batches/" + queued);
            assertTrue(Boolean.TRUE.equals(redis.hasKey(queuedKey + ":loading")));
            assertStatus(200, first, "/api/batches/" + rejected);
            assertEquals(1, firstProbe.loads(rejectedKey));
            long backoff = redis.getExpire(rejectedKey + ":loading", TimeUnit.MILLISECONDS);
            assertTrue(backoff > 0 && backoff <= RETRY_MS, "queue rejection must back off");
            assertEquals(hard, entry(rejectedKey).path("hardUntil").asLong());
        } finally {
            refresh.resume.countDown();
            requests.shutdownNow();
        }
        await(
                "successful hot rebuild",
                2500,
                () -> entry(hotKey).path("hardUntil").asLong() > hotHard);
        assertEquals("rebuilt detail", entry(hotKey).path("data").path("name").asText());
        System.out.printf(
                "HOT cachedName=%s rebuiltName=rebuilt_detail key=%s extraConcurrentGets=5 originLoads=%d originalHard=%d rebuiltHard=%d%n",
                cachedName,
                hotKey,
                firstProbe.loads(hotKey),
                hotHard,
                entry(hotKey).path("hardUntil").asLong());
        await("queued rebuild", 2500, () -> firstProbe.loads(queuedKey) == 2);
        firstProbe.queryFailures.add(rejectedKey);
        Thread.sleep(RETRY_MS + 30);
        assertStatus(200, first, "/api/batches/" + rejected);
        await(
                "failed refresh quiesced",
                2500,
                () ->
                        firstProbe.loads(rejectedKey) == 2
                                && redis.getExpire(rejectedKey + ":loading", TimeUnit.MILLISECONDS)
                                        <= RETRY_MS);
        assertEquals(hard, entry(rejectedKey).path("hardUntil").asLong());
        // Refill L1 within its usual residence time of the original hard cutoff.
        sleepUntil(hard - 900);
        int readsNearDeadline = firstProbe.reads(rejectedKey);
        assertStatus(200, first, "/api/batches/" + rejected);
        assertEquals(readsNearDeadline + 1, firstProbe.reads(rejectedKey));
        sleepUntil(hard + 45);
        assertStatus(503, first, "/api/batches/" + rejected);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(rejectedKey)));
        firstProbe.queryFailures.remove(rejectedKey);
        assertStatus(200, first, "/api/batches/" + rejected);

        // A real SELECT sees no row. Creating this exact app cancels its outstanding lock.
        long next = nextId("invite_app");
        String nextKey = key("APP", next);
        Gate absent = firstProbe.pauseAfterRead(nextKey);
        CompletableFuture<ResponseEntity<JsonNode>> old =
                CompletableFuture.supplyAsync(
                        () -> call(first, HttpMethod.GET, "/api/apps/" + next, USER, null));
        try {
            assertTrue(absent.entered.await(2, TimeUnit.SECONDS));
            assertNotNull(redis.opsForValue().get(nextKey + ":loading"));
            assertEquals(next, createApp("cancel old missing query"));
            assertNull(redis.opsForValue().get(nextKey + ":loading"));
        } finally {
            absent.resume.countDown();
        }
        assertEquals(503, old.get(3, TimeUnit.SECONDS).getStatusCodeValue());
        assertFalse(Boolean.TRUE.equals(redis.hasKey(nextKey)));
        long freshBatch = createBatch(next, 60, -100, 3600);
        publish(next, freshBatch);
        await(
                "publish consumed after interleaving",
                15000,
                () -> firstProbe.mqSuccesses(nextKey) + secondProbe.mqSuccesses(nextKey) >= 2);
        long anotherDraft = createBatch(next, 60, -100, 3600);
        Gate visible = firstProbe.pauseAfterRead(nextKey);
        CompletableFuture<ResponseEntity<JsonNode>> prePublish =
                CompletableFuture.supplyAsync(
                        () -> call(first, HttpMethod.GET, "/api/apps/" + next, USER, null));
        try {
            assertTrue(visible.entered.await(2, TimeUnit.SECONDS));
            publish(next, anotherDraft);
            assertNull(redis.opsForValue().get(nextKey + ":loading"));
        } finally {
            visible.resume.countDown();
        }
        assertEquals(503, prePublish.get(3, TimeUnit.SECONDS).getStatusCodeValue());
        assertFalse(Boolean.TRUE.equals(redis.hasKey(nextKey)));
        await(
                "second publish consumed",
                15000,
                () -> firstProbe.mqSuccesses(nextKey) + secondProbe.mqSuccesses(nextKey) >= 3);
        int loads = firstProbe.loads(nextKey);
        assertStatus(200, first, "/api/apps/" + next);
        assertEquals(
                loads + 1,
                firstProbe.loads(nextKey),
                "a canceled positive load must not populate L1");
        System.out.println(
                "PASS 2: stale L1 rebuilt once, bounded rejection and refresh failure preserve deadline;"
                        + " near-deadline L1 fill still expires, 503 then recovers; actual create and publish cancel negative and positive refills");
    }

    @Test
    @Order(3)
    void rollbackCompensationAndTwoInstances() throws Exception {
        long priorEvents = countDisplayEvents();
        int priorApps = number("SELECT COUNT(*) FROM invite_app");
        firstProbe.failAfterRecord = true;
        try {
            assertEquals(
                    500,
                    call(
                                    first,
                                    HttpMethod.POST,
                                    "/api/apps",
                                    OWNER,
                                    Collections.singletonMap("name", "rolled back"))
                            .getStatusCodeValue());
        } finally {
            firstProbe.failAfterRecord = false;
        }
        assertEquals(priorEvents, countDisplayEvents());
        assertEquals(priorApps, number("SELECT COUNT(*) FROM invite_app"));

        long skip = nextId("invite_app");
        String skipKey = key("APP", skip);
        assertStatus(404, first, "/api/apps/" + skip);
        firstProbe.skipImmediate.add(skipKey);
        assertEquals(skip, createApp("skip immediate"));
        assertEquals(1, firstProbe.immediateSkips.get());
        await(
                "database-driven MQ invalidation",
                15000,
                () -> firstProbe.mqSuccesses(skipKey) + secondProbe.mqSuccesses(skipKey) >= 1);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(skipKey)));
        firstProbe.skipImmediate.remove(skipKey);

        long fail = nextId("invite_app");
        String failKey = key("APP", fail);
        assertStatus(404, first, "/api/apps/" + fail);
        firstProbe.immediateFailures.add(failKey);
        AtomicInteger mqFailures = new AtomicInteger(1);
        firstProbe.mqFailures.put(failKey, mqFailures);
        secondProbe.mqFailures.put(failKey, mqFailures);
        assertEquals(fail, createApp("retry real message"));
        assertEquals(1, firstProbe.immediateFailureCount.get());
        String event = findEvent(CACHE_EVENT, fail, "APP");
        await("first MQ delete failed", 15000, () -> mqFailures.get() == 0);
        await(
                "logged consume failure",
                4000,
                () ->
                        number(
                                        "SELECT COUNT(*) FROM invite_outbox WHERE id=? "
                                                + "AND last_error LIKE 'consumer:%'",
                                        event)
                                == 1);
        // The 4.x retry delay can be longer than the negative TTL. A fresh marker proves the MQ
        // retry deleted Redis.
        redis.opsForValue().set(failKey, freshMissing(), 45, TimeUnit.SECONDS);
        await(
                "broker redelivery",
                35000,
                () -> firstProbe.mqSuccesses(failKey) + secondProbe.mqSuccesses(failKey) >= 1);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(failKey)));
        assertEquals(
                0,
                number("SELECT COUNT(*) FROM personal_code"),
                "cache routing must not issue any code");
        firstProbe.immediateFailures.remove(failKey);
        assertStatus(404, first, "/api/apps/" + fail);
        assertFalse(
                redis.hasKey(failKey),
                "existing draft app stays hidden and is not negatively cached");
        System.out.printf(
                "CACHE_RETRY event=%s app=%d immediateFailure=1 mqFailure=1 redelivered=true redisDeleted=true read=hidden404%n",
                event, fail);

        redis.opsForValue().set(failKey, freshMissing(), 45, TimeUnit.SECONDS);
        resend(event);
        await(
                "duplicate cache event",
                15000,
                () -> firstProbe.mqSuccesses(failKey) + secondProbe.mqSuccesses(failKey) >= 2);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(failKey)));

        long app = createApp("two instances");
        long batch = createBatch(app, 60, -100, 3600);
        publish(app, batch);
        String cacheKey = key("BATCH", batch);
        await(
                "two-instance setup",
                15000,
                () -> firstProbe.mqSuccesses(cacheKey) + secondProbe.mqSuccesses(cacheKey) >= 2);
        String path = "/api/batches/" + batch;
        assertStatus(200, first, path);
        assertStatus(200, first, path);
        assertStatus(200, second, path);
        long fixedHard = entry(cacheKey).path("hardUntil").asLong();
        // Replay a real publish event. It evicts shared Redis and exactly one consuming L1.
        int baseline = firstProbe.mqSuccesses(cacheKey) + secondProbe.mqSuccesses(cacheKey);
        int firstBefore = firstProbe.mqSuccesses(cacheKey);
        Gate deletion = new Gate();
        firstProbe.pauseMq.put(cacheKey, deletion);
        secondProbe.pauseMq.put(cacheKey, deletion);
        try {
            resend(findEvent(CACHE_EVENT, batch, "BATCH"));
            assertTrue(deletion.entered.await(10, TimeUnit.SECONDS));
            // Fill both L1s immediately before allowing shared L2 deletion.
            assertStatus(200, first, path);
            assertStatus(200, second, path);
            db.update("UPDATE issue_batch SET name='two instance updated' WHERE id=?", batch);
        } finally {
            deletion.resume.countDown();
            firstProbe.pauseMq.remove(cacheKey);
            secondProbe.pauseMq.remove(cacheKey);
        }
        await(
                "publish replay",
                15000,
                () ->
                        firstProbe.mqSuccesses(cacheKey) + secondProbe.mqSuccesses(cacheKey)
                                > baseline);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(cacheKey)));
        ServletWebServerApplicationContext other =
                firstProbe.mqSuccesses(cacheKey) > firstBefore ? second : first;
        assertEquals("batch display", detail(other, path).path("name").asText());
        assertFalse(redis.hasKey(cacheKey), "other instance served its resident L1");
        long deletedObservedAt = System.nanoTime();
        int before = firstProbe.loads(cacheKey) + secondProbe.loads(cacheKey);
        Thread.sleep(LOCAL_MS + 35);
        assertEquals("two instance updated", detail(second, path).path("name").asText());
        assertEquals("two instance updated", detail(first, path).path("name").asText());
        System.out.printf(
                "TWO_L1 key=%s afterMqOtherRead=old afterLocalMs=%d bothRead=updated%n",
                cacheKey, LOCAL_MS);
        assertEquals(before + 1, firstProbe.loads(cacheKey) + secondProbe.loads(cacheKey));
        assertTrue(entry(cacheKey).path("hardUntil").asLong() > fixedHard);
        System.out.println(
                "PASS 3: rollback couples row + outbox; skipped/failed immediate delete recovered from MQ;"
                        + " actual broker redelivery and duplicate deletion; both instances rejoin L2 after "
                        + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - deletedObservedAt)
                        + "ms from observed deletion");
    }

    @Test
    @Order(4)
    void originalIssueActivateAndExpiry() {
        long app = createApp("business regression");
        long activatedBatch = createBatch(app, 60, -100, 3600);
        long expiredBatch = createBatch(app, 3, -100, 3600);
        publish(app, activatedBatch);
        publish(app, expiredBatch);
        long claimed = claim(activatedBatch, USER);
        assertEquals(claimed, claim(activatedBatch, USER));
        assertEquals(
                409,
                call(first, HttpMethod.POST, "/api/batches/" + expiredBatch + "/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                404,
                call(first, HttpMethod.GET, "/api/claims/" + claimed, OTHER, null)
                        .getStatusCodeValue());
        JsonNode issued = waitForCode(claimed, USER);
        String originalCode = issued.path("code").asText();
        String originalExpiry = issued.path("expireAt").asText();
        int encryptedRows =
                number(
                        "SELECT COUNT(*) FROM personal_code WHERE claim_id=? AND code_ciphertext<>?",
                        claimed,
                        originalCode);
        assertEquals(1, encryptedRows);

        assertEquals(
                404,
                call(
                                first,
                                HttpMethod.POST,
                                "/api/codes/activate",
                                OTHER,
                                activation(app, originalCode))
                        .getStatusCodeValue());
        assertEquals(
                200,
                call(
                                first,
                                HttpMethod.POST,
                                "/api/codes/activate",
                                USER,
                                activation(app, originalCode))
                        .getStatusCodeValue());
        assertEquals(
                1, number("SELECT COUNT(*) FROM user_app_qualification WHERE claim_id=?", claimed));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM app_slot WHERE claim_id=? AND status='ACTIVE'",
                        claimed));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM issue_batch WHERE id=? AND reserved=0 AND activated=1",
                        activatedBatch));
        int beforeDuplicate = firstProbe.issueCalls(claimed) + secondProbe.issueCalls(claimed);
        first.getBean(InviteMessaging.class).submitClaim(claimed);
        await(
                "duplicate claim consumed",
                10000,
                () ->
                        firstProbe.issueCalls(claimed) + secondProbe.issueCalls(claimed)
                                > beforeDuplicate);
        JsonNode duplicate =
                call(first, HttpMethod.GET, "/api/claims/" + claimed, USER, null)
                        .getBody()
                        .path("data");
        assertTrue(
                originalCode.equals(duplicate.path("code").asText()),
                "duplicate must preserve the same code");
        assertEquals(originalExpiry, duplicate.path("expireAt").asText());
        assertEquals(1, number("SELECT COUNT(*) FROM personal_code WHERE claim_id=?", claimed));

        long expiring = claim(expiredBatch, OTHER);
        JsonNode expiringCode = waitForCode(expiring, OTHER);
        await(
                "actual scheduled broker message",
                20000,
                () ->
                        number(
                                        "SELECT COUNT(*) FROM personal_code "
                                                + "WHERE claim_id=? AND status='EXPIRED'",
                                        expiring)
                                == 1);
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM invite_claim WHERE id=? AND reservation_state='RELEASED'",
                        expiring));
        assertEquals(0, number("SELECT COUNT(*) FROM app_slot WHERE claim_id=?", expiring));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM issue_batch WHERE id=? AND reserved=0 AND activated=0",
                        expiredBatch));
        assertEquals(
                409,
                call(
                                first,
                                HttpMethod.POST,
                                "/api/codes/activate",
                                OTHER,
                                activation(app, expiringCode.path("code").asText()))
                        .getStatusCodeValue());

        await(
                "Redis quota and slot recovery",
                12000,
                () ->
                        "4"
                                        .equals(
                                                redis.opsForValue()
                                                        .get(
                                                                "invite:p1:{app:"
                                                                        + app
                                                                        + "}:batch:"
                                                                        + expiredBatch
                                                                        + ":stock"))
                                && !Boolean.TRUE.equals(
                                        redis.hasKey("invite:p1:{app:" + app + "}:user:42")));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM invite_outbox WHERE id='legacy-outbox' AND aggregate_id=40"));
        assertThrows(
                DataAccessException.class,
                () ->
                        db.update(
                                "INSERT INTO invite_outbox "
                                        + "(id,aggregate_id,event_type,attempt,payload,status) VALUES ('bad-null',NULL,'ISSUE_REQUESTED',1,'{}','NEW')"));
        assertThrows(
                DataAccessException.class,
                () ->
                        db.update(
                                "INSERT INTO invite_outbox "
                                        + "(id,aggregate_id,event_type,attempt,payload,status) VALUES ('bad-fk',999999,'ISSUE_REQUESTED',1,'{}','NEW')"));
        assertThrows(
                DataAccessException.class,
                () ->
                        db.update(
                                "INSERT INTO invite_outbox "
                                        + "(id,aggregate_id,event_type,attempt,payload,status) VALUES ('bad-unique',40,'ISSUE_REQUESTED',1,'{}','NEW')"));
        System.out.println(
                "PASS 4: 202, dedupe and cross-batch exclusion; real issue+duplicate, private query, activate;"
                        + " delayed expiry with scan disabled after startup, DB/Redis reconciliation and migration constraints");
    }

    @Test
    @Order(20)
    void reusableLimits() throws Exception {
        com.hmdp.limiter.LimitPolicies a = first.getBean(com.hmdp.limiter.LimitPolicies.class);
        com.hmdp.limiter.LimitPolicies b = second.getBean(com.hmdp.limiter.LimitPolicies.class);
        assertEquals(10000, a.require("claim").getTotal());
        assertEquals(100, a.require("claim").getUser());
        assertEquals("resource", a.require("claim").getScope());
        long app = createApp("limit checks");
        long batch = createBatch(app, 60, -100, 3600);
        publish(app, batch);
        await(
                "publish delivered before cache warmup",
                15000,
                () ->
                        firstProbe.mqSuccesses(key("BATCH", batch))
                                        + secondProbe.mqSuccesses(key("BATCH", batch))
                                >= 2);
        String appPath = "/api/apps/" + app;
        String batchPath = "/api/batches/" + batch;
        detail(first, appPath);
        detail(first, appPath);
        for (int dimension = 0; dimension < 3; dimension++) {
            for (com.hmdp.limiter.LimitPolicies settings : Arrays.asList(a, b)) {
                com.hmdp.limiter.LimitPolicies.Policy rule = settings.require("display");
                rule.setEnabled(true);
                rule.setWindowMs(300);
                rule.setTotal(dimension == 0 ? 2 : 0);
                rule.setUser(dimension == 1 ? 2 : 0);
                rule.setIp(dimension == 2 ? 2 : 0);
            }
            Thread.sleep(1100);
            assertStatus(200, first, appPath);
            assertEquals(
                    200,
                    call(second, HttpMethod.GET, batchPath, dimension == 1 ? USER : OTHER, null)
                            .getStatusCodeValue());
            assertStatus(429, first, "/api/apps/99999999");
            assertEquals(
                    401, call(first, HttpMethod.GET, appPath, null, null).getStatusCodeValue());
            String suffix = dimension == 0 ? "total" : dimension == 1 ? "user:41" : "ip:127.0.0.1";
            String quota = "invite:p1:{limit}:display:" + suffix;
            assertEquals(2L, redis.opsForZSet().zCard(quota));
            assertTrue(redis.getExpire(quota, TimeUnit.MILLISECONDS) <= 300);
            System.out.printf(
                    "LIMIT key=%s statuses=[200,200,429] members=%d windowMs=300%n",
                    quota, redis.opsForZSet().zCard(quota));
            // A rejected display request cannot consume the independent claim quota.
            assertEquals(
                    503,
                    call(first, HttpMethod.POST, "/api/batches/99999999/claims", USER, null)
                            .getStatusCodeValue());
            Thread.sleep(350);
            assertStatus(200, first, batchPath);
        }
        a.require("claim").setUser(1);
        a.require("claim").setWindowMs(300);
        Thread.sleep(1100);
        assertEquals(
                503,
                call(first, HttpMethod.POST, "/api/batches/99999998/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                429,
                call(first, HttpMethod.POST, "/api/batches/99999997/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                503,
                call(first, HttpMethod.POST, "/api/batches/99999997/claims", OTHER, null)
                        .getStatusCodeValue());
        assertStatus(200, second, appPath);
        // Disabled claim policy must not disable display.
        a.require("claim").setEnabled(false);
        assertEquals(
                503,
                call(first, HttpMethod.POST, "/api/batches/99999997/claims", USER, null)
                        .getStatusCodeValue());
        a.require("claim").setEnabled(true);
        for (com.hmdp.limiter.LimitPolicies settings : Arrays.asList(a, b)) {
            settings.require("display").setWindowMs(1500);
            settings.require("display").setTotal(3);
            settings.require("display").setUser(0);
            settings.require("display").setIp(0);
        }
        Thread.sleep(1100);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> outcomes = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                ServletWebServerApplicationContext target = i % 2 == 0 ? first : second;
                outcomes.add(
                        pool.submit(
                                () ->
                                        call(target, HttpMethod.GET, appPath, USER, null)
                                                .getStatusCodeValue()));
            }
            int allowed = 0;
            for (Future<Integer> outcome : outcomes) {
                int status = outcome.get();
                assertTrue(status == 200 || status == 429);
                if (status == 200) allowed++;
            }
            assertEquals(3, allowed);
            assertEquals(3L, redis.opsForZSet().zCard("invite:p1:{limit}:display:total"));
        } finally {
            pool.shutdownNow();
        }
        // Exercise atomic refusal with all dimensions enabled.
        a.require("claim").setWindowMs(1500);
        a.require("claim").setTotal(10);
        a.require("claim").setUser(1);
        a.require("claim").setIp(10);
        Thread.sleep(1600);
        assertEquals(
                503,
                call(first, HttpMethod.POST, "/api/batches/99999996/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                429,
                call(first, HttpMethod.POST, "/api/batches/99999995/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                0L, redis.opsForZSet().zCard("invite:p1:{limit}:claim:total:resource:99999995"));
        assertEquals(1L, redis.opsForZSet().zCard("invite:p1:{limit}:claim:ip:127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> a.require("unknown"));
        // Execute the unchanged Lua repeatedly inside one Redis command, with distinct request
        // members.
        String lua =
                new String(
                        java.nio.file.Files.readAllBytes(
                                java.nio.file.Paths.get("src/main/resources/claim-limit.lua")),
                        java.nio.charset.StandardCharsets.UTF_8);
        String wrapped =
                "local function run() "
                        + lua
                        + " end "
                        + "for n=1,30 do ARGV[2]='same-command-'..n; run() end return redis.call('ZCARD',KEYS[1])";
        org.springframework.data.redis.core.script.DefaultRedisScript<Long> script =
                new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                        wrapped, Long.class);
        String sameTime = "invite:p1:{limit}:verify:same-time";
        assertEquals(
                30L,
                redis.execute(
                        script, Collections.singletonList(sameTime), "1000", "unused", "100"));
        java.util.Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>>
                members = redis.opsForZSet().rangeWithScores(sameTime, 0, -1);
        assertTrue(
                members.stream().map(t -> t.getScore()).distinct().count() < 30,
                "multiple unique members must coexist at the same millisecond");
        // Interface scope shares the total across batches, while a disabled user/IP dimension
        // creates no key.
        a.require("claim").setScope("policy");
        a.require("claim").setTotal(1);
        a.require("claim").setUser(0);
        a.require("claim").setIp(0);
        assertEquals(
                503,
                call(first, HttpMethod.POST, "/api/batches/99999994/claims", USER, null)
                        .getStatusCodeValue());
        assertEquals(
                429,
                call(first, HttpMethod.POST, "/api/batches/99999993/claims", OTHER, null)
                        .getStatusCodeValue());
        System.out.println(
                "PASS limits: all three HTTP dimensions, cache-hit throttling, shared detail routes/resources,"
                        + " two instances, single member per allowed request, 401, TTL recovery, claim isolation and cross-batch user quota");
    }

    /** The fixture releases all clients together. Each job still uses the normal HTTP endpoint. */
    private List<ResponseEntity<JsonNode>> parallelPosts(
            List<Callable<ResponseEntity<JsonNode>>> clients) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(clients.size());
        CountDownLatch ready = new CountDownLatch(clients.size()), start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (Callable<ResponseEntity<JsonNode>> client : clients)
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    assertTrue(start.await(5, TimeUnit.SECONDS));
                                    return client.call();
                                }));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<ResponseEntity<JsonNode>> results = new ArrayList<>();
            for (Future<ResponseEntity<JsonNode>> f : futures)
                results.add(f.get(8, TimeUnit.SECONDS));
            return results;
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private ResponseEntity<JsonNode> postClaim(long batch, String token) {
        return call(first, HttpMethod.POST, "/api/batches/" + batch + "/claims", token, null);
    }

    private void checkBatch(
            long app, long batch, int remaining, int reserved, int activated, int claims) {
        assertEquals(Integer.toString(remaining), redis.opsForValue().get(stock(app, batch)));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM issue_batch WHERE id=? AND reserved=? AND activated=?",
                        batch,
                        reserved,
                        activated));
        assertEquals(claims, number("SELECT COUNT(*) FROM invite_claim WHERE batch_id=?", batch));
        assertEquals(
                claims,
                number(
                        "SELECT COUNT(*) FROM personal_code p JOIN invite_claim c ON c.id=p.claim_id WHERE c.batch_id=?",
                        batch));
        System.out.printf(
                "BALANCE app=%d batch=%d redis=%d reserved=%d activated=%d claims=codes=%d%n",
                app, batch, remaining, reserved, activated, claims);
    }

    @Test
    @Order(6)
    void reservationAdmission() throws Exception {
        long app = createApp("three places"), batch = createBatch(app, 120, -100, 3600);
        db.update("UPDATE issue_batch SET total=3 WHERE id=?", batch);
        publish(app, batch);
        List<Callable<ResponseEntity<JsonNode>>> clients = new ArrayList<>();
        List<String> accounts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String phone = "1380013890" + i;
            // Independent authenticated sessions in this round's DB and Redis.
            String token = "quota-it-" + i;
            db.update("INSERT INTO tb_user(phone) VALUES (?)", phone);
            int id = number("SELECT id FROM tb_user WHERE phone=?", phone);
            redis.opsForHash().put("invite:p1:login:token:" + token, "id", Integer.toString(id));
            accounts.add(token);
            clients.add(() -> postClaim(batch, token));
        }
        List<ResponseEntity<JsonNode>> results = parallelPosts(clients);
        Set<Long> winners = new HashSet<>();
        for (int i = 0; i < results.size(); i++) {
            ResponseEntity<JsonNode> r = results.get(i);
            if (r.getStatusCodeValue() == 409) {
                assertEquals("SOLD_OUT", r.getBody().path("errorMsg").asText());
                continue;
            }
            assertEquals(202, r.getStatusCodeValue());
            long id = r.getBody().path("data").path("claimId").asLong();
            assertTrue(winners.add(id));
            waitForCode(id, accounts.get(i));
            assertEquals(id, claim(batch, accounts.get(i)));
            JsonNode task =
                    first.getBean(AsyncClaims.class)
                            .parse(first.getBean(AsyncClaims.class).body(id));
            assertEquals(
                    task.path("token").asText(),
                    redis.opsForValue().get(slot(app, task.path("user").asLong())));
        }
        assertEquals(3, winners.size());
        assertEquals(
                3,
                number("SELECT COUNT(*) FROM app_slot WHERE app_id=? AND status='RESERVED'", app));
        assertEquals(3, redis.keys("invite:p1:{app:" + app + "}:user:*").size());
        checkBatch(app, batch, 0, 3, 0, 3);
        System.out.printf("QUOTA requests=6 accepted=%s soldOut=3 sameBatchReplays=3%n", winners);

        long cross = createApp("two batches one user");
        long x = createBatch(cross, 120, -100, 3600), y = createBatch(cross, 120, -100, 3600);
        publish(cross, x);
        publish(cross, y);
        List<ResponseEntity<JsonNode>> pair =
                parallelPosts(Arrays.asList(() -> postClaim(x, USER), () -> postClaim(y, USER)));
        for (int i = 0; i < 2; i++) {
            long target = i == 0 ? x : y;
            ResponseEntity<JsonNode> response = pair.get(i);
            if (response.getStatusCodeValue() == 202) {
                long id = response.getBody().path("data").path("claimId").asLong();
                waitForCode(id, USER);
                assertEquals(
                        db.queryForObject(
                                "SELECT reservation_id FROM invite_claim WHERE id=?",
                                String.class,
                                id),
                        redis.opsForValue().get(slot(cross, 41)));
                checkBatch(cross, target, 3, 1, 0, 1);
            } else {
                assertEquals(409, response.getStatusCodeValue());
                assertEquals("OCCUPIED", response.getBody().path("errorMsg").asText());
                checkBatch(cross, target, 4, 0, 0, 0);
            }
        }
        assertEquals(1, pair.stream().filter(r -> r.getStatusCodeValue() == 202).count());
        assertEquals(1, number("SELECT COUNT(*) FROM app_slot WHERE app_id=?", cross));
        System.out.printf(
                "CROSS user=41 batches=%d,%d HTTP=%d,%d validSlots=1%n",
                x, y, pair.get(0).getStatusCodeValue(), pair.get(1).getStatusCodeValue());
    }

    @Test
    @Order(7)
    void scheduledRedeliveryAndRollback() {
        long app = createApp("reconcile and retry");
        long batch = createBatch(app, 120, -100, 3600);
        publish(app, batch);
        AsyncClaims async = first.getBean(AsyncClaims.class);
        // Simulate the crash gap before the producer call, after the actual HTTP reservation.
        firstProbe.omitNextSend = true;
        long lost = claim(batch, USER);
        JsonNode record = async.parse(async.body(lost));
        assertEquals(lost, record.path("claim").asLong());
        assertEquals(record.path("token").asText(), redis.opsForValue().get(slot(app, 41)));
        Double pendingScore = redis.opsForZSet().score(AsyncClaims.PENDING, Long.toString(lost));
        assertNotNull(pendingScore);
        System.out.printf(
                "RECOVERY_RECORD claim=%d app=%s batch=%s user=%s created=%s pendingScore=%.0f slotTokenMatched=true%n",
                lost,
                record.path("app").asText(),
                record.path("batch").asText(),
                record.path("user").asText(),
                record.path("created").asText(),
                pendingScore);
        assertEquals(0, number("SELECT COUNT(*) FROM invite_claim WHERE id=?", lost));
        System.out.printf(
                "OMITTED claim=%d batch=%d user=%s pending=true recordMatchesSlot=true mysql=0%n",
                lost, batch, record.path("user").asText());
        // Advance only this entry's score; the actual scheduler and producer deliver it.
        redis.opsForZSet().add(AsyncClaims.PENDING, Long.toString(lost), 0);
        waitForCode(lost, USER);
        int before = firstProbe.issueCalls(lost) + secondProbe.issueCalls(lost);
        first.getBean(InviteMessaging.class).submitClaim(lost);
        await(
                "duplicate through broker",
                15000,
                () -> firstProbe.issueCalls(lost) + secondProbe.issueCalls(lost) > before);
        checkBatch(app, batch, 3, 1, 0, 1);

        long failed = async.reserve(batch, 42).getClaimId();
        firstProbe.failBeforeCommit = secondProbe.failBeforeCommit = failed;
        first.getBean(InviteMessaging.class).submitClaim(failed);
        try {
            await(
                    "consumer exception after rollback",
                    10000,
                    () ->
                            firstProbe.rolledBack.contains(failed)
                                    || secondProbe.rolledBack.contains(failed));
            assertEquals(0, number("SELECT COUNT(*) FROM invite_claim WHERE id=?", failed));
            assertEquals(0, number("SELECT COUNT(*) FROM personal_code WHERE claim_id=?", failed));
            assertEquals(0, number("SELECT COUNT(*) FROM app_slot WHERE claim_id=?", failed));
            assertEquals(
                    0, number("SELECT COUNT(*) FROM invite_outbox WHERE aggregate_id=?", failed));
            checkBatch(app, batch, 2, 1, 0, 1);
            System.out.printf(
                    "ROLLBACK claim=%d sqlClaim=0 sqlCode=0 sqlSlot=0 expiryEvent=0 redisSlot=%s%n",
                    failed, redis.hasKey(slot(app, 42)));
        } finally {
            firstProbe.failBeforeCommit = secondProbe.failBeforeCommit = 0;
        }
        await(
                "broker retry commits",
                25000,
                () -> number("SELECT COUNT(*) FROM personal_code WHERE claim_id=?", failed) == 1);
        checkBatch(app, batch, 2, 2, 0, 2);
        assertEquals(2, number("SELECT COUNT(*) FROM app_slot WHERE app_id=?", app));
        assertEquals(
                2,
                number(
                        "SELECT COUNT(*) FROM invite_outbox WHERE event_type='EXPIRY_CHECK' AND aggregate_id IN (?,?)",
                        lost,
                        failed));
        System.out.printf(
                "RELIABLE missedAndReplayed=%d retried=%d app=%d batch=%d%n",
                lost, failed, app, batch);
    }

    @Test
    @Order(8)
    void expiryPath() {
        boolean scan = System.getenv("INVITE_IT_SCAN_MS") != null;
        long app = createApp(scan ? "scan only" : "delayed message only");
        long batch = createBatch(app, 5, -100, 3600);
        publish(app, batch);
        AsyncClaims async = first.getBean(AsyncClaims.class);
        long id = async.reserve(batch, 41).getClaimId();
        if (scan) firstProbe.holdExpiry = secondProbe.holdExpiry = id;
        first.getBean(InviteMessaging.class).submitClaim(id);
        JsonNode issued = waitForCode(id, USER);
        long start = System.nanoTime();
        assertFalse(
                call(first, HttpMethod.POST, "/api/claims/" + id + "/expiry-check", OWNER, null)
                        .getBody()
                        .path("data")
                        .asBoolean(true));
        checkBatch(app, batch, 3, 1, 0, 1);
        await(
                "expiry transition",
                20000,
                () ->
                        number(
                                        "SELECT COUNT(*) FROM personal_code WHERE claim_id=? AND status='EXPIRED' AND expires_at<=UTC_TIMESTAMP(6)",
                                        id)
                                == 1);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (scan)
            assertEquals(
                    1,
                    number(
                            "SELECT COUNT(*) FROM invite_outbox WHERE aggregate_id=? AND event_type='EXPIRY_CHECK' AND status='NEW' AND next_retry_at>UTC_TIMESTAMP(6)",
                            id));
        assertFalse(
                call(first, HttpMethod.POST, "/api/claims/" + id + "/expiry-check", OWNER, null)
                        .getBody()
                        .path("data")
                        .asBoolean(true));
        assertEquals(
                409,
                call(
                                first,
                                HttpMethod.POST,
                                "/api/codes/activate",
                                USER,
                                activation(app, issued.path("code").asText()))
                        .getStatusCodeValue());
        await(
                "stock and slot converge",
                12000,
                () ->
                        "4".equals(redis.opsForValue().get(stock(app, batch)))
                                && !redis.hasKey(slot(app, 41)));
        checkBatch(app, batch, 4, 0, 0, 1);
        assertEquals(0, number("SELECT COUNT(*) FROM app_slot WHERE claim_id=?", id));
        assertEquals(0, number("SELECT COUNT(*) FROM user_app_qualification WHERE claim_id=?", id));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM invite_claim WHERE id=? AND reservation_state='RELEASED'",
                        id));
        if (scan) {
            db.update(
                    "UPDATE invite_outbox SET next_retry_at=UTC_TIMESTAMP(6) WHERE aggregate_id=? AND event_type='EXPIRY_CHECK'",
                    id);
            await(
                    "release held event",
                    10000,
                    () ->
                            number(
                                            "SELECT COUNT(*) FROM invite_outbox WHERE aggregate_id=? AND status='SENT'",
                                            id)
                                    == 1);
        }
        System.out.printf(
                "EXPIRY path=%s claim=%d app=%d batch=%d observedMs=%d preDue=false replay=false lateActivation=409%n",
                scan ? "scheduler" : "broker", id, app, batch, elapsed);
    }

    @Test
    @Order(9)
    void activationRace() throws Exception {
        long app = createApp("activation versus expiry"), batch = createBatch(app, 6, -100, 3600);
        publish(app, batch);
        long id = claim(batch, USER);
        JsonNode issued = waitForCode(id, USER);
        // Hold the application row so both real HTTP transactions reach their shared fence.
        firstProbe.racingApp = app;
        firstProbe.contenders = new CountDownLatch(2);
        ExecutorService clients = Executors.newSingleThreadExecutor();
        try {
            org.springframework.transaction.support.TransactionTemplate tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            first.getBean(
                                    org.springframework.transaction.PlatformTransactionManager
                                            .class));
            Future<List<ResponseEntity<JsonNode>>> pending =
                    tx.execute(
                            t -> {
                                db.queryForObject(
                                        "SELECT id FROM invite_app WHERE id=? FOR UPDATE",
                                        Long.class,
                                        app);
                                Future<List<ResponseEntity<JsonNode>>> jobs =
                                        clients.submit(
                                                () ->
                                                        parallelPosts(
                                                                Arrays.asList(
                                                                        () ->
                                                                                call(
                                                                                        first,
                                                                                        HttpMethod
                                                                                                .POST,
                                                                                        "/api/codes/activate",
                                                                                        USER,
                                                                                        activation(
                                                                                                app,
                                                                                                issued.path(
                                                                                                                "code")
                                                                                                        .asText())),
                                                                        () ->
                                                                                call(
                                                                                        first,
                                                                                        HttpMethod
                                                                                                .POST,
                                                                                        "/api/claims/"
                                                                                                + id
                                                                                                + "/expiry-check",
                                                                                        OWNER,
                                                                                        null))));
                                try {
                                    assertTrue(firstProbe.contenders.await(3, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    throw new AssertionError(e);
                                }
                                return jobs;
                            });
            List<ResponseEntity<JsonNode>> results = pending.get(8, TimeUnit.SECONDS);
            assertEquals(200, results.get(0).getStatusCodeValue());
            assertEquals(200, results.get(1).getStatusCodeValue());
            assertFalse(results.get(1).getBody().path("data").asBoolean(true));
        } finally {
            clients.shutdownNow();
            firstProbe.racingApp = 0;
        }
        await(
                "actual DB deadline",
                9000,
                () ->
                        number(
                                        "SELECT COUNT(*) FROM personal_code WHERE claim_id=? AND expires_at<=UTC_TIMESTAMP(6)",
                                        id)
                                == 1);
        assertFalse(
                call(first, HttpMethod.POST, "/api/claims/" + id + "/expiry-check", OWNER, null)
                        .getBody()
                        .path("data")
                        .asBoolean(true));
        // Replay the canonical delayed event after the real deadline; observe the actual consumer's
        // result.
        firstProbe.mqExpiry.remove(id);
        secondProbe.mqExpiry.remove(id);
        resend(
                db.queryForObject(
                        "SELECT id FROM invite_outbox WHERE aggregate_id=? AND event_type='EXPIRY_CHECK'",
                        String.class,
                        id));
        await(
                "old MQ expiry no-op",
                10000,
                () ->
                        Boolean.FALSE.equals(firstProbe.mqExpiry.get(id))
                                || Boolean.FALSE.equals(secondProbe.mqExpiry.get(id)));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM personal_code WHERE claim_id=? AND status='ACTIVATED'",
                        id));
        assertEquals(1, number("SELECT COUNT(*) FROM user_app_qualification WHERE claim_id=?", id));
        assertEquals(
                1,
                number("SELECT COUNT(*) FROM app_slot WHERE claim_id=? AND status='ACTIVE'", id));
        assertEquals(
                1,
                number(
                        "SELECT COUNT(*) FROM invite_claim WHERE id=? AND reservation_state='ACTIVE'",
                        id));
        assertTrue(redis.hasKey(slot(app, 41)));
        checkBatch(app, batch, 3, 0, 1, 1);
        System.out.printf(
                "RACE claim=%d app=%d batch=%d contenders=2 activation=200 preDueExpiry=false oldMqExpiry=false qualification=1%n",
                id, app, batch);
    }

    @Test
    @Order(10)
    void independentTtl() throws Exception {
        long missing = 88000001, app = createApp("ttl-origin-before");
        String path = "/api/apps/" + missing, key = key("APP", missing);
        assertStatus(404, first, path);
        long old = entry(key).path("hardUntil").asLong();
        assertTrue(entry(key).path("notFound").asBoolean());
        assertStatus(404, first, path);
        assertEquals(1, firstProbe.loads(key));
        await("negative Redis TTL", MISSING_MS + 2000, () -> !redis.hasKey(key));
        assertStatus(404, first, path);
        assertEquals(2, firstProbe.loads(key));
        assertTrue(entry(key).path("hardUntil").asLong() > old);
        System.out.printf(
                "NEGATIVE key=%s ms=%d GETs=3 HTTP=404,404,404 originCounts=1,1,2%n",
                key, MISSING_MS);
        long batch = createBatch(app, 60, -100, 3600);
        publish(app, batch);
        String resource = "/api/apps/" + app, appKey = key("APP", app);
        await(
                "drain invalidation",
                15000,
                () -> firstProbe.mqSuccesses(appKey) + secondProbe.mqSuccesses(appKey) >= 2);
        assertEquals("ttl-origin-before", detail(first, resource).path("name").asText());
        assertStatus(200, first, resource);
        long hard = entry(appKey).path("hardUntil").asLong();
        // Isolated SQL-only update deliberately generates no invalidation event or MQ compensation.
        long events = countDisplayEvents();
        db.update("UPDATE invite_app SET name='ttl-origin-after' WHERE id=?", app);
        assertEquals("ttl-origin-before", detail(first, resource).path("name").asText());
        await("positive Redis hard expiry", HARD_MS + 2000, () -> !redis.hasKey(appKey));
        int reads = firstProbe.loads(appKey);
        assertEquals("ttl-origin-after", detail(first, resource).path("name").asText());
        assertEquals(reads + 1, firstProbe.loads(appKey));
        assertEquals(events, countDisplayEvents());
        System.out.printf(
                "HARD_TTL key=%s hard=%d redisExpired=true name=ttl-origin-before->ttl-origin-after newOriginLoads=1 newOutbox=0%n",
                appKey, hard);
    }

    private static String stock(long app, long batch) {
        return "invite:p1:{app:" + app + "}:batch:" + batch + ":stock";
    }

    private static String slot(long app, long user) {
        return "invite:p1:{app:" + app + "}:user:" + user;
    }

    private static ServletWebServerApplicationContext app(String id) {
        String topic = System.getenv("INVITE_DISPLAY_IT_TOPIC");
        if (topic == null
                || !topic.startsWith("InviteDisplayIT_")
                || !System.getenv("INVITE_DB_NAME").startsWith("invite_display_")
                || !"14".equals(System.getenv("INVITE_REDIS_DATABASE")))
            throw new IllegalStateException("Unsafe IT target");
        return (ServletWebServerApplicationContext)
                new SpringApplicationBuilder(HmDianPingApplication.class, Fixture.class)
                        .run(
                                "--server.port=0",
                                "--invite.messaging.topic=" + topic,
                                "--invite.messaging.producer-group=" + topic + "_producer",
                                "--invite.messaging.consumer-group=" + topic + "_consumer",
                                "--invite.messaging.instance-name=" + topic + "_" + id,
                                "--invite.expiry-scan-ms="
                                        + System.getenv()
                                                .getOrDefault("INVITE_IT_SCAN_MS", "1200000"),
                                "--invite.recovery-ms="
                                        + (System.getenv("INVITE_RESERVE_IT") == null
                                                ? "1000"
                                                : "1200000"),
                                "--spring.datasource.hikari.connection-init-sql=SET SESSION information_schema_stats_expiry=0",
                                "--invite.display.local-ms=" + LOCAL_MS,
                                "--invite.display.soft-ms=" + SOFT_MS,
                                "--invite.display.hard-ms=" + HARD_MS,
                                "--invite.display.missing-ms=" + MISSING_MS,
                                "--invite.display.retry-ms=" + RETRY_MS,
                                "--invite.display.load-wait-ms=" + LOAD_MS,
                                "--invite.display.lock-ms=3500",
                                "--invite.display.workers=1",
                                "--invite.display.queue-size=1",
                                "--invite.display.redis-timeout-ms=350");
    }

    private static RestTemplate http() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(5000);
        RestTemplate http = new RestTemplate(factory);
        http.setErrorHandler(
                new DefaultResponseErrorHandler() {
                    @Override
                    public boolean hasError(
                            org.springframework.http.client.ClientHttpResponse response) {
                        return false;
                    }
                });
        return http;
    }

    private ResponseEntity<JsonNode> call(
            ServletWebServerApplicationContext app,
            HttpMethod method,
            String path,
            String token,
            Object payload) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) headers.set("authorization", token);
        if (payload != null) headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(
                "http://127.0.0.1:" + app.getWebServer().getPort() + path,
                method,
                new HttpEntity<>(payload, headers),
                JsonNode.class);
    }

    private void assertStatus(int expected, ServletWebServerApplicationContext app, String path) {
        assertEquals(
                expected, call(app, HttpMethod.GET, path, USER, null).getStatusCodeValue(), path);
    }

    private JsonNode detail(ServletWebServerApplicationContext app, String path) {
        ResponseEntity<JsonNode> response = call(app, HttpMethod.GET, path, USER, null);
        assertEquals(200, response.getStatusCodeValue(), path);
        return response.getBody().path("data");
    }

    private static void fields(JsonNode data, String... expected) {
        Set<String> fields = new HashSet<>();
        data.fieldNames().forEachRemaining(fields::add);
        assertEquals(new HashSet<>(Arrays.asList(expected)), fields);
    }

    private long createApp(String name) {
        return created("/api/apps", Collections.singletonMap("name", name));
    }

    private long createBatch(long app, int duration, int opens, int closes) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "batch display");
        data.put("total", 4);
        data.put("activationSeconds", duration);
        data.put("opensAt", now.plusSeconds(opens).toString());
        data.put("closesAt", now.plusSeconds(closes).toString());
        return created("/api/apps/" + app + "/batches", data);
    }

    private long created(String path, Object request) {
        ResponseEntity<JsonNode> response = call(first, HttpMethod.POST, path, OWNER, request);
        assertEquals(200, response.getStatusCodeValue(), path);
        assertTrue(response.getBody().path("success").asBoolean());
        return response.getBody().path("data").path("id").asLong();
    }

    private void publish(long app, long batch) {
        assertEquals(
                200,
                call(first, HttpMethod.POST, publishPath(app, batch), OWNER, null)
                        .getStatusCodeValue());
    }

    private static String publishPath(long app, long batch) {
        return "/api/apps/" + app + "/batches/" + batch + "/publish";
    }

    private int number(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }

    private long nextId(String table) {
        return db.queryForObject(
                "SELECT AUTO_INCREMENT FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() "
                        + "AND TABLE_NAME=?",
                Long.class,
                table);
    }

    private long countDisplayEvents() {
        return number("SELECT COUNT(*) FROM invite_outbox WHERE event_type=?", CACHE_EVENT);
    }

    private String findEvent(String type, long id, String kind) {
        return db.queryForObject(
                "SELECT id FROM invite_outbox WHERE event_type=? AND JSON_CONTAINS(payload, "
                        + "JSON_OBJECT('id',?,'kind',?), '$.resources') ORDER BY created_at DESC LIMIT 1",
                String.class,
                type,
                id,
                kind);
    }

    private void resend(String id) {
        assertEquals(
                1,
                db.update(
                        "UPDATE invite_outbox SET status='NEW',next_retry_at=UTC_TIMESTAMP(6) WHERE id=?",
                        id));
    }

    private long claim(long batch, String token) {
        ResponseEntity<JsonNode> response =
                call(first, HttpMethod.POST, "/api/batches/" + batch + "/claims", token, null);
        assertEquals(202, response.getStatusCodeValue());
        return response.getBody().path("data").path("claimId").asLong();
    }

    private JsonNode waitForCode(long claim, String token) {
        String path = "/api/claims/" + claim;
        await(
                "queryable code",
                12000,
                () ->
                        call(first, HttpMethod.GET, path, token, null)
                                .getBody()
                                .path("data")
                                .hasNonNull("code"));
        return call(first, HttpMethod.GET, path, token, null).getBody().path("data");
    }

    private static Map<String, String> activation(long app, String code) {
        Map<String, String> values = new HashMap<>();
        values.put("appId", Long.toString(app));
        values.put("code", code);
        return values;
    }

    private static String key(String kind, long id) {
        return "invite:p1:display:{" + kind + ":" + id + "}:v1";
    }

    private JsonNode entry(String key) {
        try {
            String value = redis.opsForValue().get(key);
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String freshMissing() {
        long hard = System.currentTimeMillis() + 45000;
        return "{\"data\":null,\"notFound\":true,\"softUntil\":"
                + hard
                + ",\"hardUntil\":"
                + hard
                + "}";
    }

    private static void sleepUntil(long timestamp) throws InterruptedException {
        long delay = timestamp - System.currentTimeMillis();
        if (delay > 0) Thread.sleep(delay);
    }

    private static void await(String what, long millis, BooleanSupplier condition) {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < until) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(what, e);
            }
        }
        fail("Timed out: " + what);
    }

    @Configuration
    static class Fixture {
        @Bean
        Probe probe() {
            return new Probe();
        }
    }

    static class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
    }

    @Aspect
    static class Probe {
        @javax.annotation.Resource
        private InviteStore probeStore;
        final Map<Long, Boolean> mqExpiry = new ConcurrentHashMap<>();

        @Around("execution(* com.hmdp.service.CodeLifecycleService.expire(..))")
        public Object expiryOutcome(ProceedingJoinPoint p) throws Throwable {
            Object result = p.proceed();
            if (Thread.currentThread().getName().startsWith("ConsumeMessageThread"))
                mqExpiry.put((long) p.getArgs()[0], (Boolean) result);
            return result;
        }

        volatile boolean omitNextSend;
        volatile long failBeforeCommit, holdExpiry, racingApp;
        volatile CountDownLatch contenders;
        final Set<Long> rolledBack = ConcurrentHashMap.newKeySet();

        @Around("execution(* com.hmdp.service.InviteMessaging.submitClaim(..))")
        public Object omitSend(ProceedingJoinPoint p) throws Throwable {
            if (omitNextSend) {
                omitNextSend = false;
                return null;
            }
            return p.proceed();
        }

        @Around("execution(* com.hmdp.service.AsyncClaims.consume(..))")
        public Object observeRollback(ProceedingJoinPoint p) throws Throwable {
            try {
                return p.proceed();
            } catch (IllegalStateException e) {
                if ("IT fail before outer commit".equals(e.getMessage()))
                    rolledBack.add(failBeforeCommit);
                throw e;
            }
        }

        @Around("execution(* com.hmdp.service.ClaimCoordination.lock(..))")
        public Object racingFence(ProceedingJoinPoint p) throws Throwable {
            if (racingApp == (long) p.getArgs()[0]
                    && Thread.currentThread().getName().contains("exec-")) contenders.countDown();
            return p.proceed();
        }

        final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> loads = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> mqSuccesses = new ConcurrentHashMap<>();
        final Map<Long, AtomicInteger> issueCalls = new ConcurrentHashMap<>();
        final Map<String, Gate> pauseMq = new ConcurrentHashMap<>();
        final Map<String, Gate> paused = new ConcurrentHashMap<>();
        final Set<String> queryFailures = ConcurrentHashMap.newKeySet();
        final Set<String> redisReadFailures = ConcurrentHashMap.newKeySet();
        final Set<String> skipImmediate = ConcurrentHashMap.newKeySet();
        final Set<String> immediateFailures = ConcurrentHashMap.newKeySet();
        final Map<String, AtomicInteger> mqFailures = new ConcurrentHashMap<>();
        final AtomicInteger immediateSkips = new AtomicInteger();
        final AtomicInteger immediateFailureCount = new AtomicInteger();
        volatile boolean failAfterRecord;

        int reads(String key) {
            return count(reads, key);
        }

        int loads(String key) {
            return count(loads, key);
        }

        int mqSuccesses(String key) {
            return count(mqSuccesses, key);
        }

        int issueCalls(long id) {
            return count(issueCalls, id);
        }

        Gate pauseAfterRead(String key) {
            Gate gate = new Gate();
            paused.put(key, gate);
            return gate;
        }

        @Around("execution(* com.hmdp.service.DisplayCacheRedis.read(..))")
        public Object read(ProceedingJoinPoint point) throws Throwable {
            String key = (String) point.getArgs()[0];
            increment(reads, key);
            if (redisReadFailures.contains(key))
                throw new RedisConnectionFailureException("IT cache lookup outage");
            return point.proceed();
        }

        @Around("execution(* com.hmdp.service.InviteDisplayQuery.load(..))")
        public Object load(ProceedingJoinPoint point) throws Throwable {
            String key = DisplayCacheRedis.key((Resource) point.getArgs()[0]);
            increment(loads, key);
            if (queryFailures.contains(key))
                throw new DataAccessResourceFailureException("IT injected read failure");
            Object result = point.proceed();
            Gate gate = paused.remove(key);
            if (gate != null) {
                gate.entered.countDown();
                if (!gate.resume.await(3, TimeUnit.SECONDS))
                    throw new IllegalStateException("IT pause timed out");
            }
            return result;
        }

        @Around("execution(* com.hmdp.service.InviteDisplayInvalidation.record(..))")
        public Object record(ProceedingJoinPoint point) throws Throwable {
            Object result = point.proceed();
            if (failAfterRecord) throw new IllegalStateException("IT rollback after outbox INSERT");
            return result;
        }

        @Around("execution(* com.hmdp.service.DisplayCacheRedis.invalidate(..))")
        public Object invalidate(ProceedingJoinPoint point) throws Throwable {
            String key = (String) point.getArgs()[0];
            boolean mq = Thread.currentThread().getName().startsWith("ConsumeMessageThread");
            if (!mq && skipImmediate.contains(key)) {
                immediateSkips.incrementAndGet();
                return null;
            }
            if (!mq && immediateFailures.contains(key)) {
                immediateFailureCount.incrementAndGet();
                throw new RedisConnectionFailureException("IT injected post-commit delete failure");
            }
            AtomicInteger failures = mqFailures.get(key);
            if (mq && failures != null && failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new RedisConnectionFailureException("IT injected consumer delete failure");
            }
            Gate gate = mq ? pauseMq.get(key) : null;
            if (gate != null) {
                gate.entered.countDown();
                if (!gate.resume.await(5, TimeUnit.SECONDS))
                    throw new IllegalStateException("IT delete gate timeout");
            }
            Object result = point.proceed();
            if (mq) increment(mqSuccesses, key);
            return result;
        }

        @Around("execution(* com.hmdp.service.CodeLifecycleService.issue(..))")
        public Object issue(ProceedingJoinPoint point) throws Throwable {
            Object result = point.proceed();
            long claim = (long) point.getArgs()[0];
            if (claim == failBeforeCommit)
                throw new IllegalStateException("IT fail before outer commit");
            if (claim == holdExpiry)
                probeStore
                        .jdbc()
                        .update(
                                "UPDATE invite_outbox SET next_retry_at=UTC_TIMESTAMP(6)+INTERVAL 10 MINUTE WHERE aggregate_id=? AND event_type='EXPIRY_CHECK'",
                                claim);
            increment(issueCalls, claim);
            return result;
        }

        private static <K> void increment(Map<K, AtomicInteger> map, K key) {
            map.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
        }

        private static <K> int count(Map<K, AtomicInteger> map, K key) {
            AtomicInteger value = map.get(key);
            return value == null ? 0 : value.get();
        }
    }
}
