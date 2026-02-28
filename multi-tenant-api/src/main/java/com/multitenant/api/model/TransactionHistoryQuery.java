package com.multitenant.api.model;

import java.time.LocalDateTime;

import com.multitenant.api.model.enums.SagaStatus;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TransactionHistoryQuery {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private SagaStatus status;
    private LocalDateTime fromDate;
    private LocalDateTime toDate;
}
