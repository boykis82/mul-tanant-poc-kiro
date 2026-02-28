package com.multitenant.internal.saga;

import java.util.Map;

/**
 * SAGA 액션 함수형 인터페이스.
 * <p>정방향 액션 또는 보상 액션을 정의하며, 파라미터를 받아 결과를 반환한다.</p>
 */
@FunctionalInterface
public interface SagaAction {

    /**
     * 액션을 실행한다.
     *
     * @param parameters 액션 실행에 필요한 파라미터
     * @return 액션 실행 결과
     * @throws Exception 액션 실행 중 오류 발생 시
     */
    Map<String, Object> execute(Map<String, Object> parameters) throws Exception;
}
