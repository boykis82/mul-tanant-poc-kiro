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
public class ReplicationResult {
    private String sagaId;
    private boolean success;
    private int totalRecordCount;
    private List<TableReplicationDetail> tableDetails;
    private String errorMessage;

    /** 삭제 거부 시 참조 중인 활성 업무 목록 */
    private List<String> referencingBusinesses;
}
