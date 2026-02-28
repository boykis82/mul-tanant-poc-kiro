package com.multitenant.api.model;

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
public class SagaResult {
    private String sagaId;
    private SagaStatus status;
    private List<StepResult> stepResults;
    private String errorMessage;
}
