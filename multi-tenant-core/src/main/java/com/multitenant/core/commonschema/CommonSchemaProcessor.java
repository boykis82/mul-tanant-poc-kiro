package com.multitenant.core.commonschema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.api.model.CommonSchemaSagaRequest;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.TenantOperation;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.api.service.CommonSchemaService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.saga.RetryPolicy;
import com.multitenant.internal.saga.SagaDefinition;
import com.multitenant.internal.saga.SagaManager;
import com.multitenant.internal.saga.SagaStep;

import lombok.extern.slf4j.Slf4j;

/**
 * 공통 스키마 변경 처리 구현체.
 * <p>
 * 테넌트에 종속되지 않는 공통 데이터(빌링, 수납 등)에 대한 변경 처리를 수행한다.
 * 공통 스키마만 변경하는 경우 단일 트랜잭션으로 처리하고,
 * 공통 스키마와 테넌트 스키마를 동시에 변경하는 경우 SAGA 패턴으로 조율한다.
 * </p>
 */
@Slf4j
@Service
public class CommonSchemaProcessor implements CommonSchemaService {

    /** 옵션 1: 데이터 복제 방식 */
    static final String OPTION_REPLICATION = "REPLICATION";
    /** 옵션 2: REST API 호출 방식 */
    static final String OPTION_REST_API = "REST_API";

    private final TenantDataSourceManager tenantDataSourceManager;
    private final SagaManager sagaManager;
    private final RestClient restClient;

    public CommonSchemaProcessor(TenantDataSourceManager tenantDataSourceManager,
                                 SagaManager sagaManager,
                                 RestClient.Builder restClientBuilder) {
        this.tenantDataSourceManager = tenantDataSourceManager;
        this.sagaManager = sagaManager;
        this.restClient = restClientBuilder.build();
    }

    /**
     * 공통 스키마 단일 트랜잭션 변경을 처리한다.
     * <p>
     * 수납 처리 등 공통 스키마 데이터만 변경하는 경우 단일 트랜잭션으로 처리한다.
     * 공통 스키마는 모든 테넌트 connection에서 접근 가능하므로, sourceTenant의
     * SqlSessionFactory를 사용하여 공통 스키마 변경을 수행한다.
     * 원본/대상 테넌트의 데이터 출처를 파라미터에 기록하여 출처를 명확히 구분한다.
     * 오류 발생 시 트랜잭션이 자동 롤백된다.
     * </p>
     *
     * @param request 공통 스키마 변경 요청 정보
     * @return 처리 결과 (성공/실패, 처리 건수, 작업 유형)
     */
    @Override
    public CommonSchemaResult processSingleTransaction(CommonSchemaRequest request) {
        validateRequest(request);

        String statement = "commonSchema." + request.getOperationType();
        log.info("공통 스키마 단일 트랜잭션 시작 - operationType: {}, sourceTenant: {}, targetTenant: {}, contractId: {}",
                request.getOperationType(), request.getSourceTenant(),
                request.getTargetTenant(), request.getContractId());

        SqlSessionFactory sqlSessionFactory = tenantDataSourceManager.getSqlSessionFactory(request.getSourceTenant());

        try (SqlSession session = sqlSessionFactory.openSession()) {
            Map<String, Object> params = buildParams(request);
            int affected = session.update(statement, params);
            session.commit();

            log.info("공통 스키마 단일 트랜잭션 완료 - operationType: {}, affected: {}건",
                    request.getOperationType(), affected);

            return CommonSchemaResult.builder()
                    .success(true)
                    .recordCount(affected)
                    .operationType(request.getOperationType())
                    .build();

        } catch (Exception e) {
            log.error("공통 스키마 단일 트랜잭션 실패 - operationType: {}, error: {}",
                    request.getOperationType(), e.getMessage(), e);

            return CommonSchemaResult.builder()
                    .success(false)
                    .recordCount(0)
                    .operationType(request.getOperationType())
                    .errorMessage("공통 스키마 변경 실패: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 공통 스키마와 테넌트 스키마를 동시에 변경한다 (SAGA 패턴).
     * <p>
     * 옵션 1 (REPLICATION): 공통 스키마 변경 → 테넌트 스키마 변경 (로컬 DB)
     * 옵션 2 (REST_API): 공통 스키마 로컬 트랜잭션 → 원본 테넌트 REST API 변경
     * 오류 시 보상 트랜잭션으로 공통 스키마 및 테넌트 스키마를 복원한다.
     * </p>
     *
     * @param request 공통 스키마 + 테넌트 변경 SAGA 요청
     * @return SAGA 실행 결과
     */
    @Override
    public SagaResult processWithTenantChanges(CommonSchemaSagaRequest request) {
        validateSagaRequest(request);

        CommonSchemaRequest csRequest = request.getCommonSchemaRequest();
        log.info("공통 스키마 + 테넌트 SAGA 시작 - option: {}, operationType: {}, source: {}, target: {}, contractId: {}",
                request.getImplementationOption(), csRequest.getOperationType(),
                csRequest.getSourceTenant(), csRequest.getTargetTenant(), csRequest.getContractId());

        try {
            SagaDefinition definition = buildSagaDefinition(request);
            SagaResult result = sagaManager.execute(definition);

            log.info("공통 스키마 + 테넌트 SAGA 완료 - sagaId: {}, status: {}",
                    result.getSagaId(), result.getStatus());
            return result;

        } catch (Exception e) {
            log.error("공통 스키마 + 테넌트 SAGA 실패", e);
            return SagaResult.builder()
                    .sagaId(UUID.randomUUID().toString())
                    .status(SagaStatus.FAILED)
                    .stepResults(Collections.emptyList())
                    .errorMessage("SAGA 실행 실패: " + e.getMessage())
                    .build();
        }
    }

    // ── SAGA 정의 빌드 ──

    /**
     * CommonSchemaSagaRequest로부터 SagaDefinition을 구성한다.
     * <p>
     * Step 1: 공통 스키마 변경 (sourceTenant의 SqlSessionFactory 사용)
     * Step 2+: 테넌트 스키마 변경 (REPLICATION → 로컬 DB, REST_API → REST 호출)
     * </p>
     */
    SagaDefinition buildSagaDefinition(CommonSchemaSagaRequest request) {
        CommonSchemaRequest csRequest = request.getCommonSchemaRequest();
        String option = request.getImplementationOption();
        List<SagaStep> steps = new ArrayList<>();

        // Step 1: 공통 스키마 변경
        steps.add(buildCommonSchemaStep(csRequest));

        // Step 2+: 테넌트 스키마 변경
        List<TenantOperation> tenantOps = request.getTenantOperations();
        for (int i = 0; i < tenantOps.size(); i++) {
            TenantOperation op = tenantOps.get(i);
            String stepName = "테넌트변경-" + (i + 1) + "-" + op.getOperationName();

            if (OPTION_REST_API.equals(option)) {
                steps.add(buildRestApiTenantStep(stepName, op));
            } else {
                steps.add(buildLocalDbTenantStep(stepName, op));
            }
        }

        return SagaDefinition.builder()
                .sagaId(UUID.randomUUID().toString())
                .transactionType("COMMON_SCHEMA")
                .sourceTenant(csRequest.getSourceTenant())
                .targetTenant(csRequest.getTargetTenant())
                .contractId(csRequest.getContractId())
                .steps(steps)
                .build();
    }

    /**
     * 공통 스키마 변경 SagaStep을 생성한다.
     */
    private SagaStep buildCommonSchemaStep(CommonSchemaRequest csRequest) {
        Map<String, Object> params = buildParams(csRequest);

        return SagaStep.builder()
                .stepName("공통스키마변경-" + csRequest.getOperationType())
                .targetTenant("COMMON")
                .action(actionParams -> executeCommonSchemaChange(csRequest))
                .compensationAction(actionParams -> compensateCommonSchemaChange(csRequest))
                .parameters(params)
                .build();
    }

    /**
     * 로컬 DB 기반 테넌트 변경 SagaStep을 생성한다 (REPLICATION 옵션).
     */
    private SagaStep buildLocalDbTenantStep(String stepName, TenantOperation op) {
        String tenantId = op.getTargetTenant();
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();
        params.put("tenantId", tenantId);
        params.put("operationName", op.getOperationName());

        return SagaStep.builder()
                .stepName(stepName)
                .targetTenant(tenantId)
                .action(actionParams -> executeLocalTenantOperation(tenantId, op))
                .compensationAction(actionParams -> compensateLocalTenantOperation(tenantId, op))
                .parameters(params)
                .build();
    }

    /**
     * REST API 기반 테넌트 변경 SagaStep을 생성한다 (REST_API 옵션).
     * 재시도 정책(최대 3회)을 적용한다.
     */
    private SagaStep buildRestApiTenantStep(String stepName, TenantOperation op) {
        String tenantId = op.getTargetTenant();
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();
        params.put("tenantId", tenantId);
        params.put("operationName", op.getOperationName());

        return SagaStep.builder()
                .stepName(stepName)
                .targetTenant(tenantId)
                .action(actionParams -> executeRestApiTenantOperation(tenantId, op))
                .compensationAction(actionParams -> compensateRestApiTenantOperation(tenantId, op))
                .retryPolicy(RetryPolicy.defaultPolicy())
                .parameters(params)
                .build();
    }

    // ── 공통 스키마 오퍼레이션 ──

    /**
     * 공통 스키마 변경을 실행한다.
     * 공통 스키마는 모든 테넌트 connection에서 접근 가능하므로 sourceTenant의 SqlSessionFactory를 사용한다.
     */
    Map<String, Object> executeCommonSchemaChange(CommonSchemaRequest csRequest) {
        String statement = "commonSchema." + csRequest.getOperationType();
        Map<String, Object> params = buildParams(csRequest);

        log.debug("공통 스키마 변경 실행 - statement: {}, tenant: {}", statement, csRequest.getSourceTenant());

        SqlSessionFactory sqlSessionFactory = tenantDataSourceManager.getSqlSessionFactory(csRequest.getSourceTenant());

        try (SqlSession session = sqlSessionFactory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("공통 스키마 변경 완료 - operation: {}, affected: {}건",
                    csRequest.getOperationType(), affected);
            return Map.of("affected", affected, "operationType", csRequest.getOperationType());
        }
    }

    /**
     * 공통 스키마 변경을 보상한다.
     * 공통 스키마는 모든 테넌트 connection에서 접근 가능하므로 sourceTenant의 SqlSessionFactory를 사용한다.
     */
    Map<String, Object> compensateCommonSchemaChange(CommonSchemaRequest csRequest) {
        String statement = "commonSchema.compensate_" + csRequest.getOperationType();
        Map<String, Object> params = buildParams(csRequest);

        log.debug("공통 스키마 보상 실행 - statement: {}, tenant: {}", statement, csRequest.getSourceTenant());

        SqlSessionFactory sqlSessionFactory = tenantDataSourceManager.getSqlSessionFactory(csRequest.getSourceTenant());

        try (SqlSession session = sqlSessionFactory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("공통 스키마 보상 완료 - operation: {}, affected: {}건",
                    csRequest.getOperationType(), affected);
            return Map.of("compensated", true, "affected", affected);
        }
    }

    // ── 로컬 DB 테넌트 오퍼레이션 ──

    /**
     * 로컬 DB를 통해 테넌트 오퍼레이션을 실행한다.
     */
    Map<String, Object> executeLocalTenantOperation(String tenantId, TenantOperation op) {
        SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);
        String statement = "commonSchema." + op.getOperationName();
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();

        log.debug("로컬 DB 테넌트 오퍼레이션 실행 - tenant: {}, statement: {}", tenantId, statement);

        try (SqlSession session = factory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("로컬 DB 테넌트 오퍼레이션 완료 - tenant: {}, operation: {}, affected: {}건",
                    tenantId, op.getOperationName(), affected);
            return Map.of("affected", affected, "tenantId", tenantId,
                    "operationName", op.getOperationName());
        }
    }

    /**
     * 로컬 DB를 통해 테넌트 보상 오퍼레이션을 실행한다.
     */
    Map<String, Object> compensateLocalTenantOperation(String tenantId, TenantOperation op) {
        TenantOperation compensation = op.getCompensationOperation();
        if (compensation == null) {
            log.warn("보상 오퍼레이션이 정의되지 않음 - tenant: {}, operation: {}",
                    tenantId, op.getOperationName());
            return Map.of("skipped", true);
        }

        SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);
        String statement = "commonSchema." + compensation.getOperationName();
        Map<String, Object> params = compensation.getParameters() != null
                ? new HashMap<>(compensation.getParameters()) : new HashMap<>();

        log.debug("로컬 DB 테넌트 보상 실행 - tenant: {}, statement: {}", tenantId, statement);

        try (SqlSession session = factory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("로컬 DB 테넌트 보상 완료 - tenant: {}, operation: {}, affected: {}건",
                    tenantId, compensation.getOperationName(), affected);
            return Map.of("compensated", true, "affected", affected);
        }
    }

    // ── REST API 테넌트 오퍼레이션 ──

    /**
     * REST API를 통해 테넌트 오퍼레이션을 실행한다.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> executeRestApiTenantOperation(String tenantId, TenantOperation op) {
        String apiUrl = "/api/tenants/" + tenantId + "/operations/" + op.getOperationName();
        log.debug("REST API 테넌트 오퍼레이션 실행 - tenant: {}, URL: {}", tenantId, apiUrl);

        Map<?, ?> response = restClient.post()
                .uri(apiUrl)
                .body(op.getParameters() != null ? op.getParameters() : Map.of())
                .retrieve()
                .body(Map.class);

        Map<String, Object> result = new HashMap<>();
        result.put("tenantId", tenantId);
        result.put("operationName", op.getOperationName());
        if (response != null) {
            response.forEach((k, v) -> result.put(String.valueOf(k), v));
        }

        log.info("REST API 테넌트 오퍼레이션 완료 - tenant: {}, operation: {}", tenantId, op.getOperationName());
        return result;
    }

    /**
     * REST API를 통해 테넌트 보상 오퍼레이션을 실행한다.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> compensateRestApiTenantOperation(String tenantId, TenantOperation op) {
        TenantOperation compensation = op.getCompensationOperation();
        if (compensation == null) {
            log.warn("REST API 보상 오퍼레이션이 정의되지 않음 - tenant: {}, operation: {}",
                    tenantId, op.getOperationName());
            return Map.of("skipped", true);
        }

        String apiUrl = "/api/tenants/" + tenantId + "/operations/" + compensation.getOperationName();
        log.debug("REST API 테넌트 보상 실행 - tenant: {}, URL: {}", tenantId, apiUrl);

        Map<?, ?> response = restClient.post()
                .uri(apiUrl)
                .body(compensation.getParameters() != null ? compensation.getParameters() : Map.of())
                .retrieve()
                .body(Map.class);

        Map<String, Object> result = new HashMap<>();
        result.put("compensated", true);
        if (response != null) {
            response.forEach((k, v) -> result.put(String.valueOf(k), v));
        }

        log.info("REST API 테넌트 보상 완료 - tenant: {}, operation: {}", tenantId, compensation.getOperationName());
        return result;
    }

    // ── SAGA 요청 유효성 검증 ──

    /**
     * SAGA 요청의 유효성을 검증한다.
     */
    private void validateSagaRequest(CommonSchemaSagaRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("CommonSchemaSagaRequest는 null일 수 없습니다");
        }
        if (request.getCommonSchemaRequest() == null) {
            throw new IllegalArgumentException("commonSchemaRequest는 필수입니다");
        }
        if (request.getTenantOperations() == null || request.getTenantOperations().isEmpty()) {
            throw new IllegalArgumentException("tenantOperations는 최소 1개 이상이어야 합니다");
        }
        if (request.getImplementationOption() == null || request.getImplementationOption().isBlank()) {
            throw new IllegalArgumentException("implementationOption은 필수입니다 (REPLICATION 또는 REST_API)");
        }
        validateRequest(request.getCommonSchemaRequest());
    }

    /**
     * 요청 파라미터에 데이터 출처 정보를 포함하여 빌드한다.
     * <p>원본/대상 테넌트의 데이터 출처를 명확히 구분하여 기록한다 (요구사항 4.9).</p>
     */
    Map<String, Object> buildParams(CommonSchemaRequest request) {
        Map<String, Object> params = new HashMap<>();
        if (request.getParameters() != null) {
            params.putAll(request.getParameters());
        }
        params.put("sourceTenant", request.getSourceTenant());
        params.put("targetTenant", request.getTargetTenant());
        params.put("contractId", request.getContractId());
        params.put("operationType", request.getOperationType());
        params.put("dataOriginSource", request.getSourceTenant());
        params.put("dataOriginTarget", request.getTargetTenant());
        return params;
    }

    /**
     * 요청 유효성을 검증한다.
     */
    private void validateRequest(CommonSchemaRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("CommonSchemaRequest는 null일 수 없습니다");
        }
        if (request.getOperationType() == null || request.getOperationType().isBlank()) {
            throw new IllegalArgumentException("operationType은 필수입니다");
        }
        if (request.getSourceTenant() == null || request.getSourceTenant().isBlank()) {
            throw new IllegalArgumentException("sourceTenant는 필수입니다");
        }
        if (request.getTargetTenant() == null || request.getTargetTenant().isBlank()) {
            throw new IllegalArgumentException("targetTenant는 필수입니다");
        }
    }
}
