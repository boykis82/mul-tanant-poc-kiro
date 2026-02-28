package com.multitenant.internal.entity;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SAGA 트랜잭션 엔티티.
 * <p>SAGA_TRANSACTION 테이블과 매핑되며, SAGA 트랜잭션의 메인 정보를 관리한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SagaTransactionEntity {

    /** SAGA ID (UUID, PK) */
    private String sagaId;

    /** 트랜잭션 유형 (REPLICATION, CROSS_TENANT, COMMON_SCHEMA) */
    private String transactionType;

    /** 상태 (STARTED, IN_PROGRESS, SUCCESS, FAILED, COMPENSATED, MANUAL_RECOVERY_REQUIRED) */
    private String status;

    /** 원본 테넌트 */
    private String sourceTenant;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 계약 ID */
    private String contractId;

    /** 시작 일시 */
    private LocalDateTime startedAt;

    /** 완료 일시 */
    private LocalDateTime completedAt;

    /** 오류 메시지 */
    private String errorMessage;
}
