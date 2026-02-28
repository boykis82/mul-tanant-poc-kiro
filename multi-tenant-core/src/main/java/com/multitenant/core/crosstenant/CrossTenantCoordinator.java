package com.multitenant.core.crosstenant;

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
import org.springframework.web.client.RestClientException;

import com.multitenant.api.model.CrossTenantQueryRequest;
import com.multitenant.api.model.CrossTenantQueryResult;
import com.multitenant.api.model.CrossTenantTransactionRequest;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.StepResult;
import com.multitenant.api.model.TenantOperation;
import com.multitenant.api.model.TransactionHistory;
import com.multitenant.api.model.TransactionHistoryQuery;
import com.multitenant.api.model.TransactionStatus;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.api.service.CrossTenantService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.SagaStepLogEntity;
import com.multitenant.internal.entity.SagaTransactionEntity;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.saga.RetryPolicy;
import com.multitenant.internal.saga.SagaDefinition;
import com.multitenant.internal.saga.SagaManager;
import com.multitenant.internal.saga.SagaStep;

import lombok.extern.slf4j.Slf4j;

/**
 * 크로스테넌트 트랜잭션 조율 구현체.
 * <p>
 * 업무처리동의된 상태에서 원본 테넌트와 대상 테넌트의 데이터를 조회하고,
 * 크로스테넌트 변경을 SAGA 패턴으로 관리한다.
 * </p>
 * <ul>
 *   <li>옵션 1 (REPLICATION): 대상 테넌트 변경 → 원본 테넌트 변경 (로컬 DB)</li>
 *   <li>옵션 2 (REST_API): 대상 테넌트 로컬 변경 → 원본 테넌트 REST API 호출</li>
 * </ul>
 */
@Slf4j
@Service
public class CrossTenantCoordinator implements CrossTenantService {

    /** 옵션 1: 데이터 복제 방식 */
    static final String OPTION_REPLICATION = "REPLICATION";
    /** 옵션 2: REST API 호출 방식 */
    static final String OPTION_REST_API = "REST_API";

    private final TenantDataSourceManager tenantDataSourceManager;
    private final RestClient restClient;
    private final SagaManager sagaManager;
    private final SagaTransactionMapper sagaTransactionMapper;
    private final SagaStepLogMapper sagaStepLogMapper;

    public CrossTenantCoordinator(TenantDataSourceManager tenantDataSourceManager,
                                  RestClient.Builder restClientBuilder,
                                  SagaManager sagaManager,
                                  SagaTransactionMapper sagaTransactionMapper,
                                  SagaStepLogMapper sagaStepLogMapper) {
        this.tenantDataSourceManager = tenantDataSourceManager;
        this.restClient = restClientBuilder.build();
        this.sagaManager = sagaManager;
        this.sagaTransactionMapper = sagaTransactionMapper;
        this.sagaStepLogMapper = sagaStepLogMapper;
    }

    /**
     * 크로스테넌트 데이터를 복제 데이터 기반으로 조회한다 (옵션 1).
     * <p>
     * 대상 테넌트의 SqlSessionFactory를 사용하여 복제된 원본 데이터(sourceData)와
     * 대상 테넌트의 로컬 데이터(targetData)를 함께 조회한다.
     * </p>
     */
    @Override
    public CrossTenantQueryResult queryReplicated(CrossTenantQueryRequest request) {
        log.info("크로스테넌트 복제 기반 조회 시작 - source: {}, target: {}, contractId: {}",
                request.getSourceTenant(), request.getTargetTenant(), request.getContractId());

        try {
            SqlSessionFactory targetFactory =
                    tenantDataSourceManager.getSqlSessionFactory(request.getTargetTenant());

            List<Map<String, Object>> sourceData =
                    queryReplicatedSourceData(targetFactory, request);
            List<Map<String, Object>> targetData =
                    queryLocalData(targetFactory, request);

            log.info("크로스테넌트 복제 기반 조회 완료 - sourceData: {}건, targetData: {}건",
                    sourceData.size(), targetData.size());

            return CrossTenantQueryResult.builder()
                    .success(true)
                    .sourceData(sourceData)
                    .targetData(targetData)
                    .build();

        } catch (IllegalArgumentException e) {
            log.error("크로스테넌트 복제 기반 조회 실패 - 테넌트 미등록: {}", e.getMessage());
            return CrossTenantQueryResult.builder()
                    .success(false)
                    .sourceData(Collections.emptyList())
                    .targetData(Collections.emptyList())
                    .errorMessage("테넌트 미등록: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("크로스테넌트 복제 기반 조회 실패", e);
            return CrossTenantQueryResult.builder()
                    .success(false)
                    .sourceData(Collections.emptyList())
                    .targetData(Collections.emptyList())
                    .errorMessage("조회 실패: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 크로스테넌트 데이터를 REST API 기반으로 조회한다 (옵션 2).
     */
    @Override
    public CrossTenantQueryResult queryViaApi(CrossTenantQueryRequest request) {
        log.info("크로스테넌트 REST API 기반 조회 시작 - source: {}, target: {}, contractId: {}",
                request.getSourceTenant(), request.getTargetTenant(), request.getContractId());

        try {
            List<Map<String, Object>> sourceData =
                    querySourceDataViaApi(request);

            SqlSessionFactory targetFactory =
                    tenantDataSourceManager.getSqlSessionFactory(request.getTargetTenant());
            List<Map<String, Object>> targetData =
                    queryLocalData(targetFactory, request);

            log.info("크로스테넌트 REST API 기반 조회 완료 - sourceData: {}건, targetData: {}건",
                    sourceData.size(), targetData.size());

            return CrossTenantQueryResult.builder()
                    .success(true)
                    .sourceData(sourceData)
                    .targetData(targetData)
                    .build();

        } catch (RestClientException e) {
            log.error("크로스테넌트 REST API 조회 실패 - API 호출 오류: {}", e.getMessage());
            return CrossTenantQueryResult.builder()
                    .success(false)
                    .sourceData(Collections.emptyList())
                    .targetData(Collections.emptyList())
                    .errorMessage("REST API 호출 실패: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("크로스테넌트 REST API 기반 조회 실패", e);
            return CrossTenantQueryResult.builder()
                    .success(false)
                    .sourceData(Collections.emptyList())
                    .targetData(Collections.emptyList())
                    .errorMessage("조회 실패: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 크로스테넌트 변경을 SAGA 패턴으로 실행한다.
     * <p>
     * 옵션 1 (REPLICATION): 대상 테넌트 DB 변경 → 원본 테넌트 DB 변경 (로컬 SqlSession)
     * 옵션 2 (REST_API): 대상 테넌트 로컬 DB 변경 → 원본 테넌트 REST API 호출
     * </p>
     * <p>원본 테넌트의 데이터 변경은 항상 원본 테넌트 스키마에 반영된다.</p>
     */
    @Override
    public SagaResult executeTransaction(CrossTenantTransactionRequest request) {
        String operationType = request.getOperationType();
        log.info("크로스테넌트 트랜잭션 실행 시작 - source: {}, target: {}, contractId: {}, option: {}",
                request.getSourceTenant(), request.getTargetTenant(),
                request.getContractId(), operationType);

        try {
            SagaDefinition definition = buildSagaDefinition(request);
            SagaResult result = sagaManager.execute(definition);

            logTransactionResult(request, result);
            return result;

        } catch (IllegalArgumentException e) {
            log.error("크로스테넌트 트랜잭션 실패 - 잘못된 요청: {}", e.getMessage());
            return SagaResult.builder()
                    .sagaId(UUID.randomUUID().toString())
                    .status(SagaStatus.FAILED)
                    .stepResults(Collections.emptyList())
                    .errorMessage("잘못된 요청: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("크로스테넌트 트랜잭션 실패", e);
            return SagaResult.builder()
                    .sagaId(UUID.randomUUID().toString())
                    .status(SagaStatus.FAILED)
                    .stepResults(Collections.emptyList())
                    .errorMessage("트랜잭션 실패: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 트랜잭션 상태를 조회한다.
     *
     * @param transactionId SAGA 트랜잭션 ID
     * @return 트랜잭션 상태 DTO, 존재하지 않으면 null
     */
    @Override
    public TransactionStatus getTransactionStatus(String transactionId) {
        SagaTransactionEntity entity = sagaTransactionMapper.selectById(transactionId);
        if (entity == null) {
            return null;
        }
        return TransactionStatus.builder()
                .sagaId(entity.getSagaId())
                .status(SagaStatus.valueOf(entity.getStatus()))
                .transactionType(entity.getTransactionType())
                .sourceTenant(entity.getSourceTenant())
                .targetTenant(entity.getTargetTenant())
                .startedAt(entity.getStartedAt())
                .completedAt(entity.getCompletedAt())
                .errorMessage(entity.getErrorMessage())
                .build();
    }

    /**
     * 트랜잭션 처리 이력을 조회한다.
     *
     * @param query 조회 조건 (sourceTenant, targetTenant, contractId, status, fromDate, toDate)
     * @return 트랜잭션 이력 목록 (각 이력에 Step 결과 포함)
     */
    @Override
    public List<TransactionHistory> getTransactionHistory(TransactionHistoryQuery query) {
        List<SagaTransactionEntity> transactions = sagaTransactionMapper.selectByQuery(query);
        if (transactions == null || transactions.isEmpty()) {
            return Collections.emptyList();
        }

        List<TransactionHistory> historyList = new ArrayList<>();
        for (SagaTransactionEntity txn : transactions) {
            List<SagaStepLogEntity> stepLogs = sagaStepLogMapper.selectBySagaId(txn.getSagaId());

            List<StepResult> steps = Collections.emptyList();
            if (stepLogs != null && !stepLogs.isEmpty()) {
                steps = stepLogs.stream()
                        .map(stepLog -> StepResult.builder()
                                .stepName(stepLog.getStepName())
                                .targetTenant(stepLog.getTargetTenant())
                                .status(stepLog.getStatus())
                                .errorMessage(stepLog.getErrorMessage())
                                .build())
                        .toList();
            }

            historyList.add(TransactionHistory.builder()
                    .sagaId(txn.getSagaId())
                    .transactionType(txn.getTransactionType())
                    .status(SagaStatus.valueOf(txn.getStatus()))
                    .sourceTenant(txn.getSourceTenant())
                    .targetTenant(txn.getTargetTenant())
                    .contractId(txn.getContractId())
                    .startedAt(txn.getStartedAt())
                    .completedAt(txn.getCompletedAt())
                    .steps(steps)
                    .build());
        }
        return historyList;
    }

    // ── SAGA 정의 빌드 메서드 ──

    /**
     * CrossTenantTransactionRequest로부터 SagaDefinition을 구성한다.
     * <p>
     * 각 TenantOperation을 SagaStep으로 변환하며, operationType에 따라
     * 원본 테넌트 변경 방식(로컬 DB / REST API)을 결정한다.
     * </p>
     */
    SagaDefinition buildSagaDefinition(CrossTenantTransactionRequest request) {
        String operationType = request.getOperationType();
        if (operationType == null || operationType.isBlank()) {
            throw new IllegalArgumentException("operationType은 필수입니다 (REPLICATION 또는 REST_API)");
        }

        List<TenantOperation> operations = request.getOperations();
        if (operations == null || operations.isEmpty()) {
            throw new IllegalArgumentException("operations는 최소 1개 이상이어야 합니다");
        }

        List<SagaStep> steps = new ArrayList<>();

        // 대상 테넌트 오퍼레이션과 원본 테넌트 오퍼레이션을 분리
        List<TenantOperation> targetOps = new ArrayList<>();
        List<TenantOperation> sourceOps = new ArrayList<>();

        for (TenantOperation op : operations) {
            if (request.getSourceTenant().equals(op.getTargetTenant())) {
                sourceOps.add(op);
            } else {
                targetOps.add(op);
            }
        }

        // Step 1: 대상 테넌트 변경 (항상 로컬 DB)
        for (int i = 0; i < targetOps.size(); i++) {
            TenantOperation op = targetOps.get(i);
            steps.add(buildLocalDbStep(
                    "대상테넌트변경-" + (i + 1) + "-" + op.getOperationName(),
                    op, request.getTargetTenant()));
        }

        // Step 2: 원본 테넌트 변경 (옵션에 따라 로컬 DB 또는 REST API)
        for (int i = 0; i < sourceOps.size(); i++) {
            TenantOperation op = sourceOps.get(i);
            if (OPTION_REST_API.equals(operationType)) {
                steps.add(buildRestApiStep(
                        "원본테넌트변경-" + (i + 1) + "-" + op.getOperationName(),
                        op, request.getSourceTenant()));
            } else {
                // REPLICATION 또는 기타 → 로컬 DB
                steps.add(buildLocalDbStep(
                        "원본테넌트변경-" + (i + 1) + "-" + op.getOperationName(),
                        op, request.getSourceTenant()));
            }
        }

        return SagaDefinition.builder()
                .sagaId(UUID.randomUUID().toString())
                .transactionType("CROSS_TENANT")
                .sourceTenant(request.getSourceTenant())
                .targetTenant(request.getTargetTenant())
                .contractId(request.getContractId())
                .steps(steps)
                .build();
    }

    /**
     * 로컬 DB 기반 SagaStep을 생성한다.
     * <p>SqlSession을 사용하여 해당 테넌트 스키마에 직접 변경을 수행한다.</p>
     */
    private SagaStep buildLocalDbStep(String stepName, TenantOperation op, String tenantId) {
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();
        params.put("tenantId", tenantId);
        params.put("operationName", op.getOperationName());

        return SagaStep.builder()
                .stepName(stepName)
                .targetTenant(tenantId)
                .action(actionParams -> executeLocalDbOperation(tenantId, op))
                .compensationAction(actionParams -> executeLocalDbCompensation(tenantId, op))
                .parameters(params)
                .build();
    }

    /**
     * REST API 기반 SagaStep을 생성한다.
     * <p>원본 테넌트의 REST API를 호출하여 변경을 수행한다. 재시도 정책(최대 3회)을 적용한다.</p>
     */
    private SagaStep buildRestApiStep(String stepName, TenantOperation op, String tenantId) {
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();
        params.put("tenantId", tenantId);
        params.put("operationName", op.getOperationName());

        return SagaStep.builder()
                .stepName(stepName)
                .targetTenant(tenantId)
                .action(actionParams -> executeRestApiOperation(tenantId, op))
                .compensationAction(actionParams -> executeRestApiCompensation(tenantId, op))
                .retryPolicy(RetryPolicy.defaultPolicy())
                .parameters(params)
                .build();
    }

    // ── 로컬 DB 오퍼레이션 실행 ──

    /**
     * 로컬 DB를 통해 테넌트 오퍼레이션을 실행한다.
     * <p>원본 테넌트 데이터 변경은 항상 원본 테넌트 스키마에 반영된다.</p>
     */
    Map<String, Object> executeLocalDbOperation(String tenantId, TenantOperation op) {
        SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);
        String statement = "crossTenant." + op.getOperationName();
        Map<String, Object> params = op.getParameters() != null
                ? new HashMap<>(op.getParameters()) : new HashMap<>();

        log.debug("로컬 DB 오퍼레이션 실행 - tenant: {}, statement: {}", tenantId, statement);

        try (SqlSession session = factory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("로컬 DB 오퍼레이션 완료 - tenant: {}, operation: {}, affected: {}건",
                    tenantId, op.getOperationName(), affected);
            return Map.of("affected", affected, "tenantId", tenantId,
                    "operationName", op.getOperationName());
        }
    }

    /**
     * 로컬 DB를 통해 보상 오퍼레이션을 실행한다.
     */
    Map<String, Object> executeLocalDbCompensation(String tenantId, TenantOperation op) {
        TenantOperation compensation = op.getCompensationOperation();
        if (compensation == null) {
            log.warn("보상 오퍼레이션이 정의되지 않음 - tenant: {}, operation: {}",
                    tenantId, op.getOperationName());
            return Map.of("skipped", true);
        }

        SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);
        String statement = "crossTenant." + compensation.getOperationName();
        Map<String, Object> params = compensation.getParameters() != null
                ? new HashMap<>(compensation.getParameters()) : new HashMap<>();

        log.debug("로컬 DB 보상 실행 - tenant: {}, statement: {}", tenantId, statement);

        try (SqlSession session = factory.openSession()) {
            int affected = session.update(statement, params);
            session.commit();
            log.info("로컬 DB 보상 완료 - tenant: {}, operation: {}, affected: {}건",
                    tenantId, compensation.getOperationName(), affected);
            return Map.of("compensated", true, "affected", affected);
        }
    }

    // ── REST API 오퍼레이션 실행 ──

    /**
     * REST API를 통해 원본 테넌트 오퍼레이션을 실행한다.
     * <p>원본 테넌트의 데이터 변경을 REST API를 통해 원본 테넌트에 요청한다.</p>
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> executeRestApiOperation(String tenantId, TenantOperation op) {
        String apiUrl = "/api/tenants/" + tenantId + "/operations/" + op.getOperationName();
        log.debug("REST API 오퍼레이션 실행 - tenant: {}, URL: {}", tenantId, apiUrl);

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

        log.info("REST API 오퍼레이션 완료 - tenant: {}, operation: {}", tenantId, op.getOperationName());
        return result;
    }

    /**
     * REST API를 통해 보상 오퍼레이션을 실행한다.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> executeRestApiCompensation(String tenantId, TenantOperation op) {
        TenantOperation compensation = op.getCompensationOperation();
        if (compensation == null) {
            log.warn("REST API 보상 오퍼레이션이 정의되지 않음 - tenant: {}, operation: {}",
                    tenantId, op.getOperationName());
            return Map.of("skipped", true);
        }

        String apiUrl = "/api/tenants/" + tenantId + "/operations/" + compensation.getOperationName();
        log.debug("REST API 보상 실행 - tenant: {}, URL: {}", tenantId, apiUrl);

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

        log.info("REST API 보상 완료 - tenant: {}, operation: {}", tenantId, compensation.getOperationName());
        return result;
    }

    // ── 트랜잭션 결과 로깅 ──

    /**
     * 트랜잭션 결과(성공/실패/보상완료)와 각 테넌트별 처리 내역을 로깅한다.
     */
    private void logTransactionResult(CrossTenantTransactionRequest request, SagaResult result) {
        log.info("크로스테넌트 트랜잭션 완료 - sagaId: {}, status: {}, source: {}, target: {}, contractId: {}",
                result.getSagaId(), result.getStatus(),
                request.getSourceTenant(), request.getTargetTenant(), request.getContractId());

        if (result.getStepResults() != null) {
            for (var stepResult : result.getStepResults()) {
                log.info("  Step [{}] - tenant: {}, status: {}{}",
                        stepResult.getStepName(), stepResult.getTargetTenant(),
                        stepResult.getStatus(),
                        stepResult.getErrorMessage() != null
                                ? ", error: " + stepResult.getErrorMessage() : "");
            }
        }

        if (result.getErrorMessage() != null) {
            log.warn("크로스테넌트 트랜잭션 오류 - sagaId: {}, error: {}",
                    result.getSagaId(), result.getErrorMessage());
        }
    }

    // ── 기존 내부 메서드 ──

    /**
     * 대상 테넌트 스키마에서 복제된 원본 데이터를 조회한다.
     */
    List<Map<String, Object>> queryReplicatedSourceData(SqlSessionFactory targetFactory,
                                                         CrossTenantQueryRequest request) {
        String queryType = request.getQueryType();
        if (queryType == null || queryType.isBlank()) {
            queryType = "DEFAULT";
        }

        String statement = "crossTenant.selectReplicatedData";
        Map<String, Object> params = buildQueryParams(request);

        try (SqlSession session = targetFactory.openSession()) {
            return session.selectList(statement, params);
        }
    }

    /**
     * 대상 테넌트의 로컬 데이터를 조회한다.
     */
    List<Map<String, Object>> queryLocalData(SqlSessionFactory targetFactory,
                                              CrossTenantQueryRequest request) {
        String statement = "crossTenant.selectLocalData";
        Map<String, Object> params = buildQueryParams(request);

        try (SqlSession session = targetFactory.openSession()) {
            return session.selectList(statement, params);
        }
    }

    /**
     * REST API를 통해 원본 테넌트의 데이터를 조회한다.
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> querySourceDataViaApi(CrossTenantQueryRequest request) {
        String apiUrl = buildApiUrl(request.getSourceTenant(), request.getContractId(),
                request.getQueryType());

        log.debug("REST API 호출 - URL: {}", apiUrl);

        List<?> response = restClient.get()
                .uri(apiUrl)
                .retrieve()
                .body(List.class);

        if (response == null) {
            return Collections.emptyList();
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : response) {
            if (item instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typedMap = (Map<String, Object>) map;
                result.add(typedMap);
            }
        }
        return result;
    }

    /**
     * 조회 파라미터 맵을 구성한다.
     */
    private Map<String, Object> buildQueryParams(CrossTenantQueryRequest request) {
        Map<String, Object> params = new HashMap<>();
        params.put("sourceTenant", request.getSourceTenant());
        params.put("targetTenant", request.getTargetTenant());
        params.put("contractId", request.getContractId());
        params.put("queryType", request.getQueryType());
        if (request.getParameters() != null) {
            params.putAll(request.getParameters());
        }
        return params;
    }

    /**
     * 원본 테넌트 REST API URL을 구성한다.
     */
    String buildApiUrl(String sourceTenant, String contractId, String queryType) {
        String baseUrl = "/api/tenants/" + sourceTenant
                + "/contracts/" + contractId + "/data";
        if (queryType != null && !queryType.isBlank()) {
            baseUrl += "?queryType=" + queryType;
        }
        return baseUrl;
    }
}
