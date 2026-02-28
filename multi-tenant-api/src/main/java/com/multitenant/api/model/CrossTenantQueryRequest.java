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
public class CrossTenantQueryRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String queryType;
    private Map<String, Object> parameters;
}
