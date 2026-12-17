package com.hmdp.dto;

import lombok.Value;

import java.time.LocalDateTime;

@Value
public class BatchDetailView {
    long id;
    long appId;
    String name;
    int total;
    LocalDateTime opensAt;
    LocalDateTime closesAt;
    int activationSeconds;
}
