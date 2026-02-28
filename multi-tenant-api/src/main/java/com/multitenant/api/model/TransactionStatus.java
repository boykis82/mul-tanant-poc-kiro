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
public class TransactionStatus {
    private String sagaId;
    private SagaStatus status;
    private String transactionType;
    private String sourceTenant;
    private String targetTenant;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;
    private String errorMessage;
}
