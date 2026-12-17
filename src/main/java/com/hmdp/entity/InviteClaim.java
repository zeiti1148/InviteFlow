package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("invite_claim")
public class InviteClaim {
    private Long id;
    private Long appId;
    private Long batchId;
    private Long userId;
    private String status;
    private Integer attempt;
    private String reservationId;
    private String reservationState;
}
