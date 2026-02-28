package com.multitenant.api.model;

import java.util.List;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CrossTenantQueryResult {
    private boolean success;
    private List<Map<String, Object>> sourceData;
    private List<Map<String, Object>> targetData;
    private String errorMessage;
}
