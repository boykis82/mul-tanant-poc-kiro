package com.multitenant.core.api;

import org.springframework.stereotype.Component;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.api.model.CommonSchemaSagaRequest;
import com.multitenant.api.model.CrossTenantQueryRequest;
import com.multitenant.api.model.CrossTenantQueryResult;
import com.multitenant.api.model.CrossTenantTransactionRequest;
import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.TransactionHistory;
import com.multitenant.api.model.TransactionHistoryQuery;
import com.multitenant.api.model.TransactionStatus;
import com.multitenant.api.service.CommonSchemaService;
import com.multitenant.api.service.CrossTenantService;
import com.multitenant.api.service.ReplicationService;

import java.util.List;

/**
 * 멀티테넌트 서비스 파사드.
 * <p>
 * ReplicationService, CrossTenantService, CommonSchemaService를 통합하여
 * 외부 소비자에게 단일 진입점을 제공한다.
 * </p>
 * <p>
 * 컴포넌트 간 연결:
 * <ul>
 *   <li>ReplicationService → ReplicationEngine</li>
 *   <li>CrossTenantService → CrossTenantCoordinator → SagaManager</li>
 *   <li>CommonSchemaService → CommonSchemaProcessor → SagaManager</li>
 * </ul>
 * </p>
 */
@Component
public class MultiTenantFacade {

    private final ReplicationService replicationService;
    private final CrossTenantService crossTenantService;
    private final CommonSchemaService commonSchemaService;

    public MultiTenantFacade(ReplicationService replicationService,
                             CrossTenantService crossTenantService,
                             CommonSchemaService commonSchemaService) {
        this.replicationService = replicationService;
        this.crossTenantService = crossTenantService;
        this.commonSchemaService = commonSchemaService;
    }

    // ── 복제 서비스 ──

    /** 업무처리동의 시 원본 테넌트 데이터를 대상 테넌트로 복제한다. */
    public ReplicationResult replicate(ReplicationRequest request) {
        return replicationService.replicate(request);
    }

    /** 업무처리동의 철회 시 대상 테넌트의 복제 데이터를 삭제한다. */
    public ReplicationResult deleteReplicated(ReplicationDeleteRequest request) {
        return replicationService.deleteReplicated(request);
    }

    // ── 크로스테넌트 서비스 ──

    /** 크로스테넌트 데이터를 복제 데이터 기반으로 조회한다 (옵션 1). */
    public CrossTenantQueryResult queryReplicated(CrossTenantQueryRequest request) {
        return crossTenantService.queryReplicated(request);
    }

    /** 크로스테넌트 데이터를 REST API 기반으로 조회한다 (옵션 2). */
    public CrossTenantQueryResult queryViaApi(CrossTenantQueryRequest request) {
        return crossTenantService.queryViaApi(request);
    }

    /** 크로스테넌트 변경을 SAGA 패턴으로 실행한다. */
    public SagaResult executeTransaction(CrossTenantTransactionRequest request) {
        return crossTenantService.executeTransaction(request);
    }

    /** 트랜잭션 상태를 조회한다. */
    public TransactionStatus getTransactionStatus(String transactionId) {
        return crossTenantService.getTransactionStatus(transactionId);
    }

    /** 트랜잭션 이력을 조회한다. */
    public List<TransactionHistory> getTransactionHistory(TransactionHistoryQuery query) {
        return crossTenantService.getTransactionHistory(query);
    }

    // ── 공통 스키마 서비스 ──

    /** 공통 스키마 단일 트랜잭션 변경을 처리한다. */
    public CommonSchemaResult processSingleTransaction(CommonSchemaRequest request) {
        return commonSchemaService.processSingleTransaction(request);
    }

    /** 공통 스키마와 테넌트 스키마를 동시에 변경한다 (SAGA 패턴). */
    public SagaResult processWithTenantChanges(CommonSchemaSagaRequest request) {
        return commonSchemaService.processWithTenantChanges(request);
    }
}
