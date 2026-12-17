package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("invite_outbox")
public class InviteOutbox {
    private String id;
    private Long aggregateId;
    private String eventType;
    private Integer attempt;
    private String payload;
    private String status;
    private String leaseToken;
    private String lastError;
    private Integer retryCount;
    private java.time.LocalDateTime leaseUntil;
    private java.time.LocalDateTime nextRetryAt;
}
