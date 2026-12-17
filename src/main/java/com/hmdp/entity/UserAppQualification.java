package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("user_app_qualification")
public class UserAppQualification {
    private Long id;
    private Long appId;
    private Long userId;
    private Long claimId;
    private java.time.LocalDateTime activatedAt;
}
