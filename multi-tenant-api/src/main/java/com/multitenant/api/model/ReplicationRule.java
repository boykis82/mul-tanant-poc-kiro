package com.multitenant.api.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationRule {
    private Long configId;
    private String tableName;
    private int replicationOrder;
    private String filterCondition;
    private String pkColumns;
    private String parentTable;
    private String parentFkColumn;
    private boolean active;
}
