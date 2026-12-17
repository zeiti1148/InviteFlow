package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("app_slot")
public class AppSlot {
    private Long appId;
    private Long userId;
    private Long claimId;
    private String status;
}
