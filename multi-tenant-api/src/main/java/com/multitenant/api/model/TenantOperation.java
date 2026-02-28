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
public class TenantOperation {
    private String targetTenant;
    private String operationName;
    private Map<String, Object> parameters;
    private TenantOperation compensationOperation;
}
