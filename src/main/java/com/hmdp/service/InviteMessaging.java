package com.hmdp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.dto.DisplayCacheInvalidated;
import com.hmdp.mapper.InviteStore;

import lombok.extern.slf4j.Slf4j;

import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;

@Slf4j
@Component
@EnableScheduling
public class InviteMessaging {
    private static final String ISSUE = "ISSUE_REQUESTED";
    private static final String EXPIRY = "EXPIRY_CHECK";
    private static final int[] DELAYS_SECONDS = {
        1, 5, 10, 30, 60, 120, 180, 240, 300, 360, 420, 480, 540, 600, 1200, 1800, 3600, 7200
    };

    @Resource
    private OutboxLeaseStore leases;
    @Resource
    private DeliveryTiming timing;
    @Resource
    private InviteStore store;
    @Resource
    private CodeLifecycleService codes;
    @Resource
    private InviteDisplayInvalidation display;
    @Resource
    private ObjectMapper json;

    @Value("${invite.nameserver}")
    private String address;

    @Value("${invite.messaging.topic:InviteEvents}")
    private String topic;

    @Value("${invite.messaging.producer-group:invite-p3-producer}")
    private String producerGroup;

    @Value("${invite.messaging.consumer-group:invite-p3-consumer}")
    private String consumerGroup;

    @Value("${invite.messaging.instance-name:}")
    private String instanceName;

    @Value("${invite.delivery.batch-size:20}")
    private int batchSize;

    @Value("${invite.delivery.max-batches:10}")
    private int maxBatches;

    @Value("${invite.delivery.budget-ms:250}")
    private long budgetMs;

    private DefaultMQProducer producer;
    private DefaultMQPushConsumer consumer;

    @PostConstruct
    public void start() throws Exception {
        if (batchSize < 1
                || batchSize > 200
                || maxBatches < 1
                || maxBatches > 100
                || budgetMs < 1
                || budgetMs > 10000) throw new IllegalArgumentException("Invalid delivery budget");
        producer = new DefaultMQProducer(producerGroup);
        if (!instanceName.isEmpty()) producer.setInstanceName(instanceName);
        producer.setNamesrvAddr(address);
        producer.setVipChannelEnabled(false);
        producer.start();

        consumer = new DefaultMQPushConsumer(consumerGroup);
        if (!instanceName.isEmpty()) consumer.setInstanceName(instanceName);
        consumer.setNamesrvAddr(address);
        consumer.setVipChannelEnabled(false);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.setMaxReconsumeTimes(5);
        consumer.subscribe(topic, "*");
        consumer.registerMessageListener(
                (MessageListenerConcurrently)
                        (messages, context) -> {
                            for (MessageExt message : messages) {
                                String eventId = null;
                                try {
                                    JsonNode payload = json.readTree(message.getBody());
                                    eventId = payload.path("eventId").asText();
                                    consume(message, eventId, payload);
                                } catch (Exception e) {
                                    if ("CLAIM_RESERVED".equals(message.getTags())) {
                                        log.warn(
                                                "Claim {} consumer failed, redelivery={} ({})",
                                                message.getKeys(),
                                                message.getReconsumeTimes(),
                                                e.getClass().getSimpleName());
                                    } else {
                                        recordConsumerError(eventId, e);
                                    }
                                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                                }
                            }
                            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                        });
        consumer.start();
        log.info(
                "Delivery bounded serial sender; consumer threads min={} max={}",
                consumer.getConsumeThreadMin(),
                consumer.getConsumeThreadMax());
    }

    @Resource
    private AsyncClaims async;

    public void submitClaim(long id) {
        String body = async.body(id);
        if (body == null) return;
        try {
            producer.send(
                    new Message(
                            topic,
                            "CLAIM_RESERVED",
                            Long.toString(id),
                            body.getBytes(StandardCharsets.UTF_8)),
                    3000);
        } catch (Exception e) {
            log.warn("Claim {} delivery uncertain; retained for reconciliation", id);
        }
    }

    @Scheduled(fixedDelayString = "${invite.claim-reconcile-ms:5000}")
    public void reconcileClaims() {
        java.util.Set<String> due =
                claimRedis
                        .opsForZSet()
                        .rangeByScore(
                                AsyncClaims.PENDING, 0, System.currentTimeMillis() - 30000, 0, 100);
        if (due == null) return;
        for (String id : due) {
            java.util.List<String> states =
                    store.jdbc()
                            .queryForList(
                                    "SELECT status FROM invite_claim WHERE id=?",
                                    String.class,
                                    Long.parseLong(id));
            if (!states.isEmpty() && !"PENDING".equals(states.get(0))) {
                claimRedis.opsForZSet().remove(AsyncClaims.PENDING, id);
                continue;
            }
            // Missing SQL row or pending processing: resend only after the grace period.
            // A send timeout is uncertainty, never grounds for quota release.
            claimRedis.opsForZSet().add(AsyncClaims.PENDING, id, System.currentTimeMillis());
            log.debug("Reconciling pending claim {}", id);
            submitClaim(Long.parseLong(id));
        }
    }

    @Resource
    private org.springframework.data.redis.core.StringRedisTemplate claimRedis;

    private void consume(MessageExt message, String eventId, JsonNode payload) throws Exception {
        if ("CLAIM_RESERVED".equals(message.getTags())) {
            async.consume(new String(message.getBody(), StandardCharsets.UTF_8));
            log.debug(
                    "Claim {} consumer committed, redelivery={}",
                    message.getKeys(),
                    message.getReconsumeTimes());
            return;
        }

        List<Map<String, Object>> rows =
                store.jdbc().queryForList("SELECT * FROM invite_outbox WHERE id=?", eventId);
        if (rows.isEmpty()) throw new IllegalStateException("Unknown event");
        Map<String, Object> row = rows.get(0);
        String type = (String) row.get("event_type");
        JsonNode canonical = json.readTree((String) row.get("payload"));
        if (!canonical.equals(payload)
                || payload.path("schemaVersion").asInt() != 1
                || !type.equals(message.getTags())) {
            throw new IllegalStateException("Invalid event");
        }
        switch (type) {
            case ISSUE:
                long issueClaim = claimId(row, payload);
                timing.mark(eventId, issueClaim, "consume_start");
                codes.issue(
                        issueClaim,
                        payload.path("reservationId").asText(),
                        payload.path("attempt").asInt());
                timing.mark(eventId, issueClaim, "issued_commit");
                break;
            case EXPIRY:
                expireOrReschedule(eventId, claimId(row, payload));
                break;
            case DisplayCacheInvalidated.TYPE:
                if (row.get("aggregate_id") != null)
                    throw new IllegalStateException("Unexpected claim aggregate");
                display.consume(json.treeToValue(payload, DisplayCacheInvalidated.class));
                break;
            default:
                throw new IllegalStateException("Unknown event type " + type);
        }
    }

    private long claimId(Map<String, Object> row, JsonNode payload) {
        long id = ((Number) row.get("aggregate_id")).longValue();
        if (payload.path("claimId").asLong() != id)
            throw new IllegalStateException("Invalid claim aggregate");
        return id;
    }

    private void expireOrReschedule(String eventId, long claim) {
        if (codes.expire(claim)) log.debug("Delayed expiry reclaimed claim {}", claim);
        if (store.jdbc()
                        .queryForObject(
                                "SELECT COUNT(*) FROM personal_code WHERE claim_id=? AND status='UNUSED'",
                                Integer.class,
                                claim)
                > 0) {
            store.jdbc()
                    .update(
                            "UPDATE invite_outbox SET status='NEW',lease_token=NULL,lease_until=NULL,"
                                    + "next_retry_at=TIMESTAMPADD(SECOND,1,UTC_TIMESTAMP(6)) WHERE id=?",
                            eventId);
        }
    }

    private void recordConsumerError(String eventId, Exception error) {
        log.warn(
                "Invite event {} consumption failed ({})",
                eventId,
                error.getClass().getSimpleName());
        if (eventId == null) return;
        try {
            store.jdbc()
                    .update(
                            "UPDATE invite_outbox SET last_error=? WHERE id=?",
                            "consumer: " + error.getClass().getSimpleName(),
                            eventId);
        } catch (Exception ignored) {
            log.debug("Could not persist consumer error for event {}", eventId);
        }
    }

    @PreDestroy
    public void stop() {
        if (consumer != null) consumer.shutdown();
        if (producer != null) producer.shutdown();
    }

    @Scheduled(fixedDelayString = "${invite.delivery.idle-ms:100}")
    public void dispatch() {
        long deadline = System.nanoTime() + budgetMs * 1000000L;
        for (int batch = 0; batch < maxBatches; batch++) {
            if (batch > 0 && System.nanoTime() >= deadline) return;
            List<Map<String, Object>> candidates =
                    store.jdbc()
                            .queryForList(
                                    "SELECT * FROM invite_outbox WHERE status='NEW' AND (next_retry_at IS NULL OR next_retry_at<=UTC_TIMESTAMP(6))"
                                            + " AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(6)) ORDER BY created_at LIMIT ?",
                                    batchSize);
            if (candidates.isEmpty()) return;
            for (Map<String, Object> row : candidates) {
                if (System.nanoTime() >= deadline) return;
                String id = (String) row.get("id");
                String token = UUID.randomUUID().toString();
                if (leases.claim(token, id) != 1) continue;
                try {
                    send(id, row);
                    leases.sent(id, token);
                } catch (Exception e) {
                    leases.failed("send: " + e.getClass().getSimpleName(), id, token);
                }
            }
        }
    }

    private void send(String id, Map<String, Object> row) throws Exception {
        String type = (String) row.get("event_type");
        Message message =
                new Message(
                        topic,
                        type,
                        id,
                        ((String) row.get("payload")).getBytes(StandardCharsets.UTF_8));
        long issueClaim = 0;
        switch (type) {
            case ISSUE:
                issueClaim = ((Number) row.get("aggregate_id")).longValue();
                timing.mark(id, issueClaim, "leased");
                timing.mark(id, issueClaim, "send_start");
                break;
            case EXPIRY:
                setExpiryDelay(message, ((Number) row.get("aggregate_id")).longValue());
                break;
            case DisplayCacheInvalidated.TYPE:
                if (row.get("aggregate_id") != null)
                    throw new IllegalStateException("Unexpected claim aggregate");
                break;
            default:
                throw new IllegalStateException("Unknown event type " + type);
        }
        SendStatus status = producer.send(message, 3000).getSendStatus();
        if (ISSUE.equals(type)) timing.mark(id, issueClaim, "send_result");
        if (status != SendStatus.SEND_OK) throw new IllegalStateException("Uncertain send");
    }

    private void setExpiryDelay(Message message, long claim) {
        Long remaining =
                store.jdbc()
                        .queryForObject(
                                "SELECT TIMESTAMPDIFF(SECOND,UTC_TIMESTAMP(6),expires_at) FROM personal_code WHERE claim_id=?",
                                Long.class,
                                claim);
        int level = 0;
        while (level < DELAYS_SECONDS.length && remaining >= DELAYS_SECONDS[level]) level++;
        if (level > 0) message.setDelayTimeLevel(level);
    }

    @Scheduled(fixedDelayString = "${invite.expiry-scan-ms:60000}")
    public void scan() {
        for (Long id :
                store.jdbc()
                        .queryForList(
                                "SELECT claim_id FROM personal_code WHERE status='UNUSED' "
                                        + "AND expires_at<=UTC_TIMESTAMP(6) ORDER BY expires_at LIMIT 100",
                                Long.class)) {
            if (codes.expire(id)) log.debug("Expiry scan reclaimed claim {}", id);
        }
    }
}
