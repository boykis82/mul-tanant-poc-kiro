package com.multitenant.api.service;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.api.model.CommonSchemaSagaRequest;
import com.multitenant.api.model.SagaResult;

/**
 * 공통 스키마 변경 처리 서비스 인터페이스.
 * <p>
 * 테넌트에 종속되지 않는 공통 데이터(빌링, 수납 등)에 대한 변경 처리를 수행한다.
 * 공통 스키마만 변경하는 경우 단일 트랜잭션으로 처리하고,
 * 공통 스키마와 테넌트 스키마를 동시에 변경하는 경우 SAGA 패턴으로 조율한다.
 * </p>
 *
 * @see CommonSchemaRequest
 * @see CommonSchemaResult
 * @see CommonSchemaSagaRequest
 * @see SagaResult
 */
public interface CommonSchemaService {

    /**
     * 공통 스키마 단일 트랜잭션 변경을 처리한다.
     * <p>
     * 수납 처리 등 공통 스키마 데이터만 변경하는 경우 단일 트랜잭션으로 처리한다.
     * 원본 테넌트와 대상 테넌트의 데이터 출처를 명확히 구분하여 기록한다.
     * 오류 발생 시 모든 변경이 롤백된다.
     * </p>
     *
     * @param request 공통 스키마 변경 요청 정보 (테넌트 정보, 계약 ID, 작업 유형, 파라미터)
     * @return 처리 결과 (성공/실패, 처리 건수, 작업 유형)
     */
    CommonSchemaResult processSingleTransaction(CommonSchemaRequest request);

    /**
     * 공통 스키마와 테넌트 스키마를 동시에 변경한다 (SAGA 패턴).
     * <p>
     * 공통 스키마 변경과 테넌트 스키마 변경이 동시에 필요한 경우 SAGA 패턴으로 조율한다.
     * 데이터 복제 방식(옵션 1)과 REST API 호출 방식(옵션 2)을 모두 지원하며,
     * 오류 발생 시 보상 트랜잭션을 실행하여 공통 스키마와 테넌트 스키마의 데이터를
     * 변경 전 상태로 복원한다.
     * </p>
     *
     * @param request SAGA 요청 정보 (공통 스키마 요청, 테넌트 작업 목록, 구현 옵션)
     * @return SAGA 실행 결과 (성공/보상완료/수동복구필요)
     */
    SagaResult processWithTenantChanges(CommonSchemaSagaRequest request);
}
