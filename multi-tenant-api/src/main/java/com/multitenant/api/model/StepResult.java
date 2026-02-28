package com.multitenant.api.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StepResult {
    private String stepName;
    private String targetTenant;
    private String status;
    private String errorMessage;
}
