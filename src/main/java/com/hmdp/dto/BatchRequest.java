package com.hmdp.dto;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class BatchRequest {
    private String name;
    private Integer total;
    private LocalDateTime opensAt;
    private LocalDateTime closesAt;
    private Integer activationSeconds;
}
