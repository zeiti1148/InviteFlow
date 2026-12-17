package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("personal_code")
public class PersonalCode {
    private Long id;
    private Long claimId;
    private String codeDigest;
    private String codeCiphertext;
    private String status;
    private java.time.LocalDateTime issuedAt;
    private java.time.LocalDateTime expiresAt;
    private java.time.LocalDateTime activatedAt;
}
