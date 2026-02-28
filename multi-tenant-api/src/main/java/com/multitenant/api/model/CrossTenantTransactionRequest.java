package com.multitenant.api.model;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CrossTenantTransactionRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String operationType;
    private List<TenantOperation> operations;
}
