package com.multitenant.internal.saga;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.enums.SagaStatus;

/**
 * SAGA 실행 엔진 인터페이스.
 * <p>Orchestration 기반 SAGA 패턴을 구현하며, 크로스테넌트 트랜잭션과
 * 공통 스키마 변경에서 공통으로 사용한다.</p>
 *
 * <ul>
 *   <li>SagaDefinition에 정의된 Step 순서대로 실행</li>
 *   <li>실패 시 이미 완료된 Step의 역순으로 보상 트랜잭션 실행</li>
 *   <li>REST API 호출 시 RetryPolicy에 따라 최대 3회 재시도</li>
 *   <li>보상 트랜잭션 3회 연속 실패 시 MANUAL_RECOVERY_REQUIRED 상태 전환</li>
 *   <li>모든 트랜잭션 상태를 SAGA_TRANSACTION, SAGA_STEP_LOG에 기록</li>
 * </ul>
 */
public interface SagaManager {

    /**
     * SAGA를 실행한다.
     *
     * @param definition SAGA 정의
     * @return SAGA 실행 결과
     */
    SagaResult execute(SagaDefinition definition);

    /**
     * SAGA 상태를 조회한다.
     *
     * @param sagaId SAGA ID
     * @return SAGA 상태
     */
    SagaStatus getStatus(String sagaId);
}
