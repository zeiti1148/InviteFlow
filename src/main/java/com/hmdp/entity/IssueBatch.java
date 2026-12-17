package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("issue_batch")
public class IssueBatch {
    private Long id;
    private Long appId;
    private String name;
    private Integer total;
    private Integer reserved;
    private Integer activated;
    private java.time.LocalDateTime opensAt;
    private java.time.LocalDateTime closesAt;
    private Integer activationSeconds;
    private String status;
}
