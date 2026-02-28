package com.multitenant.internal.saga;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SAGA 정의.
 * <p>SAGA 트랜잭션의 전체 구조를 정의하며, 실행할 Step 목록과 메타 정보를 포함한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SagaDefinition {

    /** SAGA ID (UUID) */
    private String sagaId;

    /** 트랜잭션 유형 (REPLICATION, CROSS_TENANT, COMMON_SCHEMA) */
    private String transactionType;

    /** 원본 테넌트 */
    private String sourceTenant;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 계약 ID */
    private String contractId;

    /** 실행할 Step 목록 (순서대로 실행) */
    private List<SagaStep> steps;
}
