package com.hmdp.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class IssueRequested {
    private int schemaVersion;
    private String eventId;
    private long claimId;
    private long appId;
    private long batchId;
    private long userId;
    private int attempt;
    private String reservationId;
    private int activationSeconds;
}
