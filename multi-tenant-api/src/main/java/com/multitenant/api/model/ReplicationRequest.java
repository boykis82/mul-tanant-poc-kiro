package com.multitenant.api.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String consentType;  // BUSINESS_PROCESSING, INFO_PROVISION
}
