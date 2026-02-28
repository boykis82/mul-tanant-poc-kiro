package com.multitenant.api.model;

import java.time.LocalDateTime;
import java.util.List;

import com.multitenant.api.model.enums.SagaStatus;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TransactionHistory {
    private String sagaId;
    private String transactionType;
    private SagaStatus status;
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;
    private List<StepResult> steps;
}
