package com.multitenant.api.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableReplicationDetail {
    private String tableName;
    private int recordCount;
    private String status;  // SUCCESS, FAILED, ROLLED_BACK
}
