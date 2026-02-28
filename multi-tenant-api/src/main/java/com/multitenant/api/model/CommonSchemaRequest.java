package com.multitenant.api.model;

import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CommonSchemaRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String operationType;  // PAYMENT, BILLING 등
    private Map<String, Object> parameters;
}
