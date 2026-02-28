package com.multitenant.internal.saga;

import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SAGA Step 정의.
 * <p>하나의 SAGA Step은 정방향 액션과 보상 액션으로 구성된다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SagaStep {

    /** Step 이름 */
    private String stepName;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 정방향 액션 */
    private SagaAction action;

    /** 보상 액션 */
    private SagaAction compensationAction;

    /** 재시도 정책 (REST API 호출용) */
    private RetryPolicy retryPolicy;

    /** 액션 실행 파라미터 */
    private Map<String, Object> parameters;
}
