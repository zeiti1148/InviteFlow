package com.hmdp.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class ClaimView {
    private Long claimId;
    private Long batchId;
    private String status;
    private String message;
}
