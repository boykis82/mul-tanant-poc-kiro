package com.multitenant.internal.entity;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SAGA Step 실행 이력 엔티티.
 * <p>SAGA_STEP_LOG 테이블과 매핑되며, 각 SAGA Step의 실행 상태를 기록한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SagaStepLogEntity {

    /** Step 로그 ID (PK) */
    private Long stepLogId;

    /** SAGA ID (FK) */
    private String sagaId;

    /** Step 이름 */
    private String stepName;

    /** Step 실행 순서 */
    private int stepOrder;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 상태 (PENDING, EXECUTING, SUCCESS, FAILED, COMPENSATING, COMPENSATED, COMPENSATION_FAILED) */
    private String status;

    /** 재시도 횟수 */
    private int retryCount;

    /** 시작 일시 */
    private LocalDateTime startedAt;

    /** 완료 일시 */
    private LocalDateTime completedAt;

    /** 오류 메시지 */
    private String errorMessage;
}
