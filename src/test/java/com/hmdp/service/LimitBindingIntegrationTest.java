package com.hmdp.service;

import static org.junit.jupiter.api.Assertions.*;

import com.hmdp.HmDianPingApplication;
import com.hmdp.limiter.LimitPolicies;
import com.hmdp.mapper.InviteStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

@EnabledIfEnvironmentVariable(named = "INVITE_DISPLAY_IT", matches = "true")
class LimitBindingIntegrationTest {
    @Test
    void bindingAndRemoteAddresses() throws Exception {
        run(true);
        run(false);
    }

    private void run(boolean enabled) throws Exception {
        String topic = System.getenv("INVITE_DISPLAY_IT_TOPIC");
        assertTrue(System.getenv("INVITE_DB_NAME").startsWith("invite_display_"));
        try (ServletWebServerApplicationContext app =
                (ServletWebServerApplicationContext)
                        new SpringApplicationBuilder(HmDianPingApplication.class)
                                .run(
                                        "--server.port=0",
                                        "--invite.messaging.topic=" + topic,
                                        "--invite.messaging.consumer-group=" + topic + "_consumer",
                                        "--invite.messaging.producer-group=" + topic + "_producer",
                                        "--invite.messaging.instance-name=binding-" + enabled,
                                        "--invite.limit.enabled=" + enabled,
                                        "--invite.limit.window-ms=3000",
                                        "--invite.limit.total=2",
                                        "--invite.limit.user=0",
                                        "--invite.limit.ip=0",
                                        "--invite.limit.scope=interface",
                                        "--invite.rate.policies.display.window-ms=3000",
                                        "--invite.rate.policies.display.enabled=true",
                                        "--invite.rate.policies.display.total=100",
                                        "--invite.rate.policies.display.user=100",
                                        "--invite.rate.policies.display.ip=2")) {
            LimitPolicies.Policy policy = app.getBean(LimitPolicies.class).require("claim");
            assertEquals(enabled, policy.isEnabled());
            assertEquals(3000, policy.getWindowMs());
            assertEquals(2, policy.getTotal());
            assertEquals(0, policy.getUser());
            assertEquals(0, policy.getIp());
            assertEquals("policy", policy.getScope());
            StringRedisTemplate redis = app.getBean(StringRedisTemplate.class);
            // The script has created this account in an isolated database. Exercise real login with
            // its Redis code.
            RestTemplate http = new RestTemplate();
            http.setErrorHandler(
                    new DefaultResponseErrorHandler() {
                        @Override
                        public boolean hasError(
                                org.springframework.http.client.ClientHttpResponse response) {
                            return false;
                        }
                    });
            String base = "http://127.0.0.1:" + app.getWebServer().getPort();
            http.postForEntity(base + "/user/code?phone=13800138041", null, Map.class);
            String code = redis.opsForValue().get("invite:p1:login:code:13800138041");
            Map<String, String> login = new HashMap<>();
            login.put("phone", "13800138041");
            login.put("code", code);
            String token =
                    (String) http.postForObject(base + "/user/login", login, Map.class).get("data");
            assertNotNull(token);
            HttpHeaders headers = new HttpHeaders();
            headers.set("authorization", token);
            HttpEntity<Void> request = new HttpEntity<>(headers);
            // Existing valid claim fixtures provide deterministic idempotent responses without
            // creating new reservations.
            org.springframework.jdbc.core.JdbcTemplate db = app.getBean(InviteStore.class).jdbc();
            if (enabled) {
                db.update(
                        "INSERT INTO issue_batch(id,app_id,name,total,opens_at,closes_at,activation_seconds,status) VALUES (41,40,'binding',1,UTC_TIMESTAMP(),UTC_TIMESTAMP()+INTERVAL 1 HOUR,60,'PUBLISHED')");
                for (long batch : new long[] {40, 41})
                    db.update(
                            "INSERT INTO invite_claim(app_id,batch_id,user_id,status,attempt,reservation_id,reservation_state) VALUES (?,?,41,'TERMINATED',1,?,'RELEASED')",
                            40,
                            batch,
                            "binding-" + batch);
            }
            app.getBean(ReservationRecovery.class).warm(40);
            Thread.sleep(3100);
            String quota = "invite:p1:{limit}:claim:total";
            assertEquals(202, post(http, base, 40, request));
            assertEquals(202, post(http, base, 41, request));
            if (enabled) {
                assertEquals(429, post(http, base, 40, request));
                assertEquals(2L, redis.opsForZSet().zCard(quota));
                long ttl = redis.getExpire(quota, TimeUnit.MILLISECONDS);
                assertTrue(ttl > 2000 && ttl <= 3000);
                Thread.sleep(1200);
                assertEquals(429, post(http, base, 41, request));
                Thread.sleep(1900);
                assertEquals(202, post(http, base, 41, request));
                assertEquals(1L, redis.opsForZSet().zCard(quota));
                // One prior member is still live. Add another at a later Redis time.
                String oldest = redis.opsForZSet().range(quota, 0, 0).iterator().next();
                Thread.sleep(1400);
                assertEquals(202, post(http, base, 40, request));
                String later = redis.opsForZSet().reverseRange(quota, 0, 0).iterator().next();
                assertNotEquals(oldest, later);
                assertEquals(429, post(http, base, 41, request));
                Thread.sleep(1750);
                assertEquals(202, post(http, base, 41, request));
                assertEquals(429, post(http, base, 40, request));
                assertNull(redis.opsForZSet().score(quota, oldest));
                assertNotNull(redis.opsForZSet().score(quota, later));
                assertEquals(2L, redis.opsForZSet().zCard(quota));
                System.out.println(
                        "SLIDING windowMs=3000 staggeredRequests oldestRemoved=true laterRetained=true oneNewAccepted=202 next=429");
                assertTrue(redis.keys("invite:p1:{limit}:claim:user:*").isEmpty());
                assertTrue(redis.keys("invite:p1:{limit}:claim:ip:*").isEmpty());
            } else {
                for (int n = 0; n < 4; n++) assertEquals(202, post(http, base, 40, request));
                assertFalse(redis.hasKey(quota));
            }
            String local = "127.0.0.1";
            int port = app.getWebServer().getPort();
            for (int n = 0; n < 3; n++) {
                assertEquals(n < 2 ? 200 : 429, detailFrom(local, port, token, "203.0.113." + n));
            }
            String second = System.getenv("INVITE_IT_SOURCE_IP");
            if (second != null && !second.isEmpty()) {
                assertNotEquals(local, second);
                assertEquals(200, detailFrom(second, port, token, "203.0.113.0"));
                assertEquals(
                        1L, redis.opsForZSet().zCard("invite:p1:{limit}:display:ip:" + second));
            }
            assertEquals(2L, redis.opsForZSet().zCard("invite:p1:{limit}:display:ip:" + local));
            assertTrue(redis.keys("invite:p1:{limit}:display:ip:203.0.113.*").isEmpty());
            System.out.printf(
                    "BOUND_IP claimEnabled=%s scope=interface first=%s HTTP=200,200,429 second=%s secondChecked=%s XFFkeys=0%n",
                    enabled, local, second, second != null && !second.isEmpty());
        }
    }

    private int detailFrom(String address, int port, String token, String forwarded)
            throws IOException {
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(address, 0));
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(5000);
            String request =
                    "GET /api/apps/40 HTTP/1.1\r\nHost: localhost\r\nAuthorization: "
                            + token
                            + "\r\nX-Forwarded-For: "
                            + forwarded
                            + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    socket.getInputStream(), StandardCharsets.US_ASCII));
            return Integer.parseInt(reader.readLine().split(" ")[1]);
        }
    }

    private int post(RestTemplate http, String base, long batch, HttpEntity<Void> request) {
        return http.exchange(
                        base + "/api/batches/" + batch + "/claims",
                        HttpMethod.POST,
                        request,
                        Map.class)
                .getStatusCodeValue();
    }
}
