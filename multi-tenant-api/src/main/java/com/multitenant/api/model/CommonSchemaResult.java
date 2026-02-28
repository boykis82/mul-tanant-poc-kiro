package com.multitenant.api.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CommonSchemaResult {
    private boolean success;
    private int recordCount;
    private String operationType;
    private String errorMessage;
}
