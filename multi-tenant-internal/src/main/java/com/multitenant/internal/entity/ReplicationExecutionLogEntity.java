package com.multitenant.internal.entity;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 복제/삭제 실행 이력 엔티티.
 * <p>REPL_EXECUTION_LOG 테이블과 매핑되며, 복제 및 삭제 작업의 실행 이력을 기록한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationExecutionLogEntity {

    /** 실행 ID (PK) */
    private Long executionId;

    /** 연관 SAGA ID */
    private String sagaId;

    /** 작업 유형 (REPLICATE, DELETE) */
    private String operationType;

    /** 원본 테넌트 */
    private String sourceTenant;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 계약 ID */
    private String contractId;

    /** 대상 테이블명 */
    private String tableName;

    /** 처리 건수 */
    private int recordCount;

    /** 상태 (SUCCESS, FAILED, ROLLED_BACK) */
    private String status;

    /** 시작 일시 */
    private LocalDateTime startedAt;

    /** 완료 일시 */
    private LocalDateTime completedAt;

    /** 오류 메시지 */
    private String errorMessage;
}
