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
public class CommonSchemaSagaRequest {
    private CommonSchemaRequest commonSchemaRequest;
    private List<TenantOperation> tenantOperations;
    private String implementationOption;  // REPLICATION, REST_API
}
