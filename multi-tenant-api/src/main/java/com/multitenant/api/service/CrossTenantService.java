package com.multitenant.api.service;

import java.util.List;

import com.multitenant.api.model.CrossTenantQueryRequest;
import com.multitenant.api.model.CrossTenantQueryResult;
import com.multitenant.api.model.CrossTenantTransactionRequest;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.TransactionHistory;
import com.multitenant.api.model.TransactionHistoryQuery;
import com.multitenant.api.model.TransactionStatus;

/**
 * 크로스테넌트 트랜잭션 조율 서비스 인터페이스.
 * <p>
 * 업무처리동의된 상태에서 원본 테넌트와 대상 테넌트의 데이터를 조회하고,
 * 크로스테넌트 변경을 SAGA 패턴으로 관리한다.
 * 데이터 복제 방식(옵션 1)과 REST API 호출 방식(옵션 2)을 모두 지원한다.
 * </p>
 *
 * @see CrossTenantQueryRequest
 * @see CrossTenantQueryResult
 * @see CrossTenantTransactionRequest
 * @see SagaResult
 * @see TransactionStatus
 * @see TransactionHistory
 */
public interface CrossTenantService {

    /**
     * 크로스테넌트 데이터를 복제 데이터 기반으로 조회한다 (옵션 1).
     * <p>
     * 대상 테넌트에서 원본 테넌트의 복제 데이터와 대상 테넌트의 로컬 데이터를
     * 함께 조회하여 반환한다.
     * </p>
     *
     * @param request 크로스테넌트 조회 요청 정보
     * @return 조회 결과 (원본 복제 데이터 + 대상 테넌트 데이터)
     */
    CrossTenantQueryResult queryReplicated(CrossTenantQueryRequest request);

    /**
     * 크로스테넌트 데이터를 REST API 기반으로 조회한다 (옵션 2).
     * <p>
     * 원본 테넌트의 데이터를 REST API를 통해 실시간으로 조회하여 반환한다.
     * </p>
     *
     * @param request 크로스테넌트 조회 요청 정보
     * @return 조회 결과 (REST API 조회 데이터)
     */
    CrossTenantQueryResult queryViaApi(CrossTenantQueryRequest request);

    /**
     * 크로스테넌트 변경을 SAGA 패턴으로 실행한다.
     * <p>
     * 원본 테넌트와 대상 테넌트의 변경을 SAGA 패턴으로 조율하며,
     * 실패 시 보상 트랜잭션을 실행하여 데이터를 변경 전 상태로 복원한다.
     * REST API 호출 실패 시 최대 3회 재시도하며, 보상 트랜잭션이 3회 연속 실패하면
     * 수동복구필요(MANUAL_RECOVERY_REQUIRED) 상태로 전환한다.
     * </p>
     *
     * @param request 크로스테넌트 트랜잭션 요청 정보
     * @return SAGA 실행 결과 (성공/보상완료/수동복구필요)
     */
    SagaResult executeTransaction(CrossTenantTransactionRequest request);

    /**
     * 트랜잭션 상태를 조회한다.
     *
     * @param transactionId 조회할 트랜잭션 ID (SAGA ID)
     * @return 트랜잭션 상태 정보
     */
    TransactionStatus getTransactionStatus(String transactionId);

    /**
     * 트랜잭션 처리 이력을 조회한다.
     * <p>
     * 조건에 따라 크로스테넌트 트랜잭션의 처리 이력을 조회한다.
     * </p>
     *
     * @param query 이력 조회 조건 (테넌트, 계약 ID, 상태, 기간 등)
     * @return 트랜잭션 이력 목록
     */
    List<TransactionHistory> getTransactionHistory(TransactionHistoryQuery query);
}
