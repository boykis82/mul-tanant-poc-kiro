package com.multitenant.core.crosstenant;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.SagaStepLogEntity;
import com.multitenant.internal.entity.SagaTransactionEntity;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.saga.SagaDefinition;
import com.multitenant.internal.saga.SagaManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CrossTenantCoordinatorTest {

    @Mock
    private TenantDataSourceManager tenantDataSourceManager;
    @Mock
    private RestClient.Builder restClientBuilder;
    @Mock
    private RestClient restClient;
    @Mock
    private SagaManager sagaManager;
    @Mock
    private SagaTransactionMapper sagaTransactionMapper;
    @Mock
    private SagaStepLogMapper sagaStepLogMapper;
    @Mock
    private SqlSessionFactory targetFactory;
    @Mock
    private SqlSession sqlSession;

    private CrossTenantCoordinator coordinator;

    @BeforeEach
    void setUp() {
        when(restClientBuilder.build()).thenReturn(restClient);
        coordinator = new CrossTenantCoordinator(tenantDataSourceManager, restClientBuilder, sagaManager,
                sagaTransactionMapper, sagaStepLogMapper);
    }

    private CrossTenantQueryRequest createRequest() {
        return CrossTenantQueryRequest.builder()
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C001")
                .queryType("CONTRACT")
                .build();
    }

    private CrossTenantQueryRequest createRequestWithParams() {
        return CrossTenantQueryRequest.builder()
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C001")
                .queryType("CONTRACT")
                .parameters(Map.of("status", "ACTIVE"))
                .build();
    }

    // ── queryReplicated 테스트 ──

    @Nested
    @DisplayName("queryReplicated (옵션 1: 복제 데이터 기반 조회)")
    class QueryReplicatedTests {

        @Test
        @DisplayName("복제 데이터와 로컬 데이터를 함께 조회하여 반환한다")
        void queryReplicated_success_returnsBothSourceAndTargetData() {
            List<Map<String, Object>> sourceData = List.of(
                    Map.of("CONTRACT_ID", "C001", "NAME", "계약A", "SOURCE_TENANT", "tenantA"));
            List<Map<String, Object>> targetData = List.of(
                    Map.of("CONTRACT_ID", "C002", "NAME", "계약B", "SOURCE_TENANT", "tenantB"));

            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenReturn(sqlSession);
            doReturn(sourceData).when(sqlSession).selectList(eq("crossTenant.selectReplicatedData"), any());
            doReturn(targetData).when(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

            CrossTenantQueryResult result = coordinator.queryReplicated(createRequest());

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getSourceData()).hasSize(1);
            assertThat(result.getTargetData()).hasSize(1);
            assertThat(result.getSourceData().getFirst().get("SOURCE_TENANT")).isEqualTo("tenantA");
            assertThat(result.getTargetData().getFirst().get("SOURCE_TENANT")).isEqualTo("tenantB");
            assertThat(result.getErrorMessage()).isNull();
        }

        @Test
        @DisplayName("데이터가 없으면 빈 리스트를 반환한다")
        void queryReplicated_noData_returnsEmptyLists() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.selectList(anyString(), any())).thenReturn(Collections.emptyList());

            CrossTenantQueryResult result = coordinator.queryReplicated(createRequest());

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getSourceData()).isEmpty();
            assertThat(result.getTargetData()).isEmpty();
        }

        @Test
        @DisplayName("등록되지 않은 테넌트 조회 시 실패 결과를 반환한다")
        void queryReplicated_unregisteredTenant_returnsFailure() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantB"))
                    .thenThrow(new IllegalArgumentException("등록되지 않은 테넌트입니다: tenantB"));

            CrossTenantQueryResult result = coordinator.queryReplicated(createRequest());

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getErrorMessage()).contains("테넌트 미등록");
            assertThat(result.getSourceData()).isEmpty();
            assertThat(result.getTargetData()).isEmpty();
        }

        @Test
        @DisplayName("DB 오류 발생 시 실패 결과를 반환한다")
        void queryReplicated_dbError_returnsFailure() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenThrow(new RuntimeException("DB 연결 실패"));

            CrossTenantQueryResult result = coordinator.queryReplicated(createRequest());

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getErrorMessage()).contains("조회 실패");
        }

        @Test
        @DisplayName("추가 파라미터가 조회 파라미터에 포함된다")
        void queryReplicated_withParameters_includesParamsInQuery() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.selectList(anyString(), any())).thenReturn(Collections.emptyList());

            coordinator.queryReplicated(createRequestWithParams());

            verify(sqlSession, times(2)).selectList(anyString(), argThat(params -> {
                if (params instanceof Map<?, ?> map) {
                    return "C001".equals(map.get("contractId"))
                            && "ACTIVE".equals(map.get("status"));
                }
                return false;
            }));
        }
    }

    // ── queryViaApi 테스트 ──

    @Nested
    @DisplayName("queryViaApi (옵션 2: REST API 기반 조회)")
    class QueryViaApiTests {

        @Mock
        private RestClient.RequestHeadersUriSpec<?> requestHeadersUriSpec;
        @Mock
        private RestClient.RequestHeadersSpec<?> requestHeadersSpec;
        @Mock
        private RestClient.ResponseSpec responseSpec;

        @Test
        @DisplayName("REST API로 원본 데이터를 조회하고 로컬 데이터와 함께 반환한다")
        @SuppressWarnings("unchecked")
        void queryViaApi_success_returnsBothSourceAndTargetData() {
            List<Map<String, Object>> apiResponse = List.of(
                    Map.of("CONTRACT_ID", "C001", "NAME", "계약A"));
            List<Map<String, Object>> targetData = List.of(
                    Map.of("CONTRACT_ID", "C002", "NAME", "계약B"));

            when(restClient.get()).thenReturn((RestClient.RequestHeadersUriSpec) requestHeadersUriSpec);
            when(requestHeadersUriSpec.uri(anyString())).thenReturn((RestClient.RequestHeadersSpec) requestHeadersSpec);
            when(requestHeadersSpec.retrieve()).thenReturn(responseSpec);
            when(responseSpec.body(List.class)).thenReturn(apiResponse);

            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenReturn(sqlSession);
            doReturn(targetData).when(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

            CrossTenantQueryResult result = coordinator.queryViaApi(createRequest());

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getSourceData()).hasSize(1);
            assertThat(result.getTargetData()).hasSize(1);
            assertThat(result.getSourceData().getFirst().get("CONTRACT_ID")).isEqualTo("C001");
        }

        @Test
        @DisplayName("REST API 호출 실패 시 실패 결과를 반환한다")
        @SuppressWarnings("unchecked")
        void queryViaApi_apiFailure_returnsFailure() {
            when(restClient.get()).thenReturn((RestClient.RequestHeadersUriSpec) requestHeadersUriSpec);
            when(requestHeadersUriSpec.uri(anyString())).thenReturn((RestClient.RequestHeadersSpec) requestHeadersSpec);
            when(requestHeadersSpec.retrieve()).thenThrow(new RestClientException("Connection refused"));

            CrossTenantQueryResult result = coordinator.queryViaApi(createRequest());

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getErrorMessage()).contains("REST API 호출 실패");
            assertThat(result.getSourceData()).isEmpty();
            assertThat(result.getTargetData()).isEmpty();
        }

        @Test
        @DisplayName("REST API가 null을 반환하면 빈 sourceData를 반환한다")
        @SuppressWarnings("unchecked")
        void queryViaApi_nullResponse_returnsEmptySourceData() {
            when(restClient.get()).thenReturn((RestClient.RequestHeadersUriSpec) requestHeadersUriSpec);
            when(requestHeadersUriSpec.uri(anyString())).thenReturn((RestClient.RequestHeadersSpec) requestHeadersSpec);
            when(requestHeadersSpec.retrieve()).thenReturn(responseSpec);
            when(responseSpec.body(List.class)).thenReturn(null);

            when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
            when(targetFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.selectList(anyString(), any())).thenReturn(Collections.emptyList());

            CrossTenantQueryResult result = coordinator.queryViaApi(createRequest());

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getSourceData()).isEmpty();
        }
    }

    // ── buildApiUrl 테스트 ──

    @Nested
    @DisplayName("buildApiUrl")
    class BuildApiUrlTests {

        @Test
        @DisplayName("queryType이 있으면 쿼리 파라미터로 포함한다")
        void buildApiUrl_withQueryType_includesQueryParam() {
            String url = coordinator.buildApiUrl("tenantA", "C001", "CONTRACT");
            assertThat(url).isEqualTo("/api/tenants/tenantA/contracts/C001/data?queryType=CONTRACT");
        }

        @Test
        @DisplayName("queryType이 null이면 쿼리 파라미터 없이 URL을 구성한다")
        void buildApiUrl_nullQueryType_noQueryParam() {
            String url = coordinator.buildApiUrl("tenantA", "C001", null);
            assertThat(url).isEqualTo("/api/tenants/tenantA/contracts/C001/data");
        }

        @Test
        @DisplayName("queryType이 빈 문자열이면 쿼리 파라미터 없이 URL을 구성한다")
        void buildApiUrl_emptyQueryType_noQueryParam() {
            String url = coordinator.buildApiUrl("tenantA", "C001", "");
            assertThat(url).isEqualTo("/api/tenants/tenantA/contracts/C001/data");
        }
    }

    // ── executeTransaction 테스트 ──

    @Nested
    @DisplayName("executeTransaction (크로스테넌트 트랜잭션 실행)")
    class ExecuteTransactionTests {

        @Test
        @DisplayName("옵션 1 (REPLICATION): SagaManager를 통해 대상→원본 순서로 로컬 DB 변경을 실행한다")
        void executeTransaction_replication_delegatesToSagaManager() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("updateBilling")
                                    .parameters(Map.of("amount", 1000))
                                    .compensationOperation(TenantOperation.builder()
                                            .operationName("rollbackBilling")
                                            .parameters(Map.of("amount", 1000))
                                            .build())
                                    .build(),
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("updateContract")
                                    .parameters(Map.of("status", "ACTIVE"))
                                    .compensationOperation(TenantOperation.builder()
                                            .operationName("rollbackContract")
                                            .parameters(Map.of("status", "INACTIVE"))
                                            .build())
                                    .build()
                    ))
                    .build();

            SagaResult expectedResult = SagaResult.builder()
                    .sagaId("saga-001")
                    .status(SagaStatus.SUCCESS)
                    .stepResults(List.of(
                            StepResult.builder().stepName("대상테넌트변경-1-updateBilling")
                                    .targetTenant("tenantB").status("SUCCESS").build(),
                            StepResult.builder().stepName("원본테넌트변경-1-updateContract")
                                    .targetTenant("tenantA").status("SUCCESS").build()
                    ))
                    .build();

            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(expectedResult);

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
            assertThat(result.getStepResults()).hasSize(2);

            // SagaDefinition이 올바르게 구성되었는지 검증
            verify(sagaManager).execute(argThat(def -> {
                assertThat(def.getTransactionType()).isEqualTo("CROSS_TENANT");
                assertThat(def.getSourceTenant()).isEqualTo("tenantA");
                assertThat(def.getTargetTenant()).isEqualTo("tenantB");
                assertThat(def.getContractId()).isEqualTo("C001");
                assertThat(def.getSteps()).hasSize(2);
                // 대상 테넌트 Step이 먼저
                assertThat(def.getSteps().get(0).getTargetTenant()).isEqualTo("tenantB");
                assertThat(def.getSteps().get(0).getStepName()).contains("대상테넌트변경");
                // 원본 테넌트 Step이 나중
                assertThat(def.getSteps().get(1).getTargetTenant()).isEqualTo("tenantA");
                assertThat(def.getSteps().get(1).getStepName()).contains("원본테넌트변경");
                // REPLICATION이므로 retryPolicy가 없어야 함
                assertThat(def.getSteps().get(0).getRetryPolicy()).isNull();
                assertThat(def.getSteps().get(1).getRetryPolicy()).isNull();
                return true;
            }));
        }

        @Test
        @DisplayName("옵션 2 (REST_API): 원본 테넌트 변경에 RetryPolicy가 적용된다")
        void executeTransaction_restApi_sourceStepHasRetryPolicy() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REST_API")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("updateBilling")
                                    .parameters(Map.of("amount", 1000))
                                    .build(),
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("updateContract")
                                    .parameters(Map.of("status", "ACTIVE"))
                                    .build()
                    ))
                    .build();

            SagaResult expectedResult = SagaResult.builder()
                    .sagaId("saga-002")
                    .status(SagaStatus.SUCCESS)
                    .stepResults(List.of())
                    .build();

            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(expectedResult);

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);

            verify(sagaManager).execute(argThat(def -> {
                assertThat(def.getSteps()).hasSize(2);
                // 대상 테넌트 Step: 로컬 DB, retryPolicy 없음
                assertThat(def.getSteps().get(0).getTargetTenant()).isEqualTo("tenantB");
                assertThat(def.getSteps().get(0).getRetryPolicy()).isNull();
                // 원본 테넌트 Step: REST API, retryPolicy 있음 (최대 3회)
                assertThat(def.getSteps().get(1).getTargetTenant()).isEqualTo("tenantA");
                assertThat(def.getSteps().get(1).getRetryPolicy()).isNotNull();
                assertThat(def.getSteps().get(1).getRetryPolicy().getMaxRetries()).isEqualTo(3);
                return true;
            }));
        }

        @Test
        @DisplayName("SAGA 실패 시 COMPENSATED 결과를 반환한다")
        void executeTransaction_sagaFails_returnsCompensated() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("updateBilling")
                                    .build()
                    ))
                    .build();

            SagaResult compensatedResult = SagaResult.builder()
                    .sagaId("saga-003")
                    .status(SagaStatus.COMPENSATED)
                    .stepResults(List.of(
                            StepResult.builder().stepName("대상테넌트변경-1-updateBilling")
                                    .targetTenant("tenantB").status("COMPENSATED").build()
                    ))
                    .errorMessage("Step 실패로 보상 완료")
                    .build();

            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(compensatedResult);

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
            assertThat(result.getErrorMessage()).contains("보상 완료");
        }

        @Test
        @DisplayName("SAGA 보상 실패 시 MANUAL_RECOVERY_REQUIRED를 반환한다")
        void executeTransaction_compensationFails_returnsManualRecovery() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REST_API")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("updateBilling")
                                    .build()
                    ))
                    .build();

            SagaResult manualRecoveryResult = SagaResult.builder()
                    .sagaId("saga-004")
                    .status(SagaStatus.MANUAL_RECOVERY_REQUIRED)
                    .stepResults(List.of())
                    .errorMessage("보상 트랜잭션 3회 연속 실패")
                    .build();

            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(manualRecoveryResult);

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.MANUAL_RECOVERY_REQUIRED);
        }

        @Test
        @DisplayName("operationType이 null이면 FAILED를 반환한다")
        void executeTransaction_nullOperationType_returnsFailed() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType(null)
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("updateBilling")
                                    .build()
                    ))
                    .build();

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.FAILED);
            assertThat(result.getErrorMessage()).contains("operationType");
        }

        @Test
        @DisplayName("operations가 비어있으면 FAILED를 반환한다")
        void executeTransaction_emptyOperations_returnsFailed() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(Collections.emptyList())
                    .build();

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.FAILED);
            assertThat(result.getErrorMessage()).contains("operations");
        }

        @Test
        @DisplayName("원본 테넌트 오퍼레이션만 있어도 정상 처리된다")
        void executeTransaction_sourceOnlyOperations_success() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("updateContract")
                                    .parameters(Map.of("status", "ACTIVE"))
                                    .build()
                    ))
                    .build();

            SagaResult expectedResult = SagaResult.builder()
                    .sagaId("saga-005")
                    .status(SagaStatus.SUCCESS)
                    .stepResults(List.of())
                    .build();

            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(expectedResult);

            SagaResult result = coordinator.executeTransaction(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);

            verify(sagaManager).execute(argThat(def -> {
                assertThat(def.getSteps()).hasSize(1);
                assertThat(def.getSteps().get(0).getTargetTenant()).isEqualTo("tenantA");
                assertThat(def.getSteps().get(0).getStepName()).contains("원본테넌트변경");
                return true;
            }));
        }
    }

    // ── buildSagaDefinition 테스트 ──

    @Nested
    @DisplayName("buildSagaDefinition (SAGA 정의 구성)")
    class BuildSagaDefinitionTests {

        @Test
        @DisplayName("REPLICATION 옵션: 모든 Step이 retryPolicy 없이 생성된다")
        void buildSagaDefinition_replication_noRetryPolicy() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("op1")
                                    .build(),
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("op2")
                                    .build()
                    ))
                    .build();

            SagaDefinition def = coordinator.buildSagaDefinition(request);

            assertThat(def.getTransactionType()).isEqualTo("CROSS_TENANT");
            assertThat(def.getSourceTenant()).isEqualTo("tenantA");
            assertThat(def.getTargetTenant()).isEqualTo("tenantB");
            assertThat(def.getSteps()).hasSize(2);
            // 모든 Step에 retryPolicy가 없어야 함
            def.getSteps().forEach(step ->
                    assertThat(step.getRetryPolicy()).isNull());
        }

        @Test
        @DisplayName("REST_API 옵션: 원본 테넌트 Step에만 retryPolicy가 적용된다")
        void buildSagaDefinition_restApi_sourceStepHasRetryPolicy() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REST_API")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("targetOp")
                                    .build(),
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("sourceOp")
                                    .build()
                    ))
                    .build();

            SagaDefinition def = coordinator.buildSagaDefinition(request);

            assertThat(def.getSteps()).hasSize(2);
            // 대상 테넌트: retryPolicy 없음
            assertThat(def.getSteps().get(0).getRetryPolicy()).isNull();
            // 원본 테넌트: retryPolicy 있음
            assertThat(def.getSteps().get(1).getRetryPolicy()).isNotNull();
            assertThat(def.getSteps().get(1).getRetryPolicy().getMaxRetries()).isEqualTo(3);
            assertThat(def.getSteps().get(1).getRetryPolicy().isRetryEnabled()).isTrue();
        }

        @Test
        @DisplayName("대상 테넌트 오퍼레이션이 원본 테넌트 오퍼레이션보다 먼저 실행된다")
        void buildSagaDefinition_targetStepsBeforeSourceSteps() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            // 원본 먼저 넣어도 대상이 먼저 실행되어야 함
                            TenantOperation.builder()
                                    .targetTenant("tenantA")
                                    .operationName("sourceOp")
                                    .build(),
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("targetOp")
                                    .build()
                    ))
                    .build();

            SagaDefinition def = coordinator.buildSagaDefinition(request);

            assertThat(def.getSteps()).hasSize(2);
            assertThat(def.getSteps().get(0).getTargetTenant()).isEqualTo("tenantB");
            assertThat(def.getSteps().get(1).getTargetTenant()).isEqualTo("tenantA");
        }

        @Test
        @DisplayName("SagaDefinition에 sagaId가 자동 생성된다")
        void buildSagaDefinition_autoGeneratesSagaId() {
            CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("REPLICATION")
                    .operations(List.of(
                            TenantOperation.builder()
                                    .targetTenant("tenantB")
                                    .operationName("op1")
                                    .build()
                    ))
                    .build();

            SagaDefinition def = coordinator.buildSagaDefinition(request);

            assertThat(def.getSagaId()).isNotNull().isNotEmpty();
        }
    }

    // ── 트랜잭션 상태 및 이력 조회 테스트 ──

    @Nested
    @DisplayName("getTransactionStatus 테스트")
    class GetTransactionStatusTests {

        @Test
        @DisplayName("존재하는 트랜잭션 ID로 조회하면 올바른 TransactionStatus를 반환한다")
        void returnsCorrectStatus_whenTransactionExists() {
            SagaTransactionEntity entity = SagaTransactionEntity.builder()
                    .sagaId("saga-001")
                    .transactionType("CROSS_TENANT")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .startedAt(java.time.LocalDateTime.of(2025, 1, 1, 10, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 1, 1, 10, 5))
                    .errorMessage(null)
                    .build();
            when(sagaTransactionMapper.selectById("saga-001")).thenReturn(entity);

            TransactionStatus result = coordinator.getTransactionStatus("saga-001");

            assertThat(result).isNotNull();
            assertThat(result.getSagaId()).isEqualTo("saga-001");
            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
            assertThat(result.getTransactionType()).isEqualTo("CROSS_TENANT");
            assertThat(result.getSourceTenant()).isEqualTo("tenantA");
            assertThat(result.getTargetTenant()).isEqualTo("tenantB");
            assertThat(result.getStartedAt()).isEqualTo(java.time.LocalDateTime.of(2025, 1, 1, 10, 0));
            assertThat(result.getCompletedAt()).isEqualTo(java.time.LocalDateTime.of(2025, 1, 1, 10, 5));
            assertThat(result.getErrorMessage()).isNull();
        }

        @Test
        @DisplayName("존재하지 않는 트랜잭션 ID로 조회하면 null을 반환한다")
        void returnsNull_whenTransactionNotFound() {
            when(sagaTransactionMapper.selectById("nonexistent")).thenReturn(null);

            TransactionStatus result = coordinator.getTransactionStatus("nonexistent");

            assertThat(result).isNull();
        }
    }

    @Nested
    @DisplayName("getTransactionHistory 테스트")
    class GetTransactionHistoryTests {

        @Test
        @DisplayName("조건에 맞는 트랜잭션 이력을 Step 결과와 함께 반환한다")
        void returnsHistoryWithSteps() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("tenantA")
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-100")
                    .transactionType("CROSS_TENANT")
                    .status("COMPENSATED")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .startedAt(java.time.LocalDateTime.of(2025, 6, 1, 9, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 6, 1, 9, 10))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));

            SagaStepLogEntity step1 = SagaStepLogEntity.builder()
                    .stepLogId(1L)
                    .sagaId("saga-100")
                    .stepName("대상 테넌트 변경")
                    .stepOrder(1)
                    .targetTenant("tenantB")
                    .status("SUCCESS")
                    .errorMessage(null)
                    .build();
            SagaStepLogEntity step2 = SagaStepLogEntity.builder()
                    .stepLogId(2L)
                    .sagaId("saga-100")
                    .stepName("원본 테넌트 변경")
                    .stepOrder(2)
                    .targetTenant("tenantA")
                    .status("FAILED")
                    .errorMessage("DB connection error")
                    .build();
            when(sagaStepLogMapper.selectBySagaId("saga-100")).thenReturn(List.of(step1, step2));

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            TransactionHistory history = result.get(0);
            assertThat(history.getSagaId()).isEqualTo("saga-100");
            assertThat(history.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
            assertThat(history.getContractId()).isEqualTo("C001");
            assertThat(history.getSteps()).hasSize(2);
            assertThat(history.getSteps().get(0).getStepName()).isEqualTo("대상 테넌트 변경");
            assertThat(history.getSteps().get(0).getStatus()).isEqualTo("SUCCESS");
            assertThat(history.getSteps().get(1).getStepName()).isEqualTo("원본 테넌트 변경");
            assertThat(history.getSteps().get(1).getErrorMessage()).isEqualTo("DB connection error");
        }

        @Test
        @DisplayName("조건에 맞는 트랜잭션이 없으면 빈 리스트를 반환한다")
        void returnsEmptyList_whenNoResults() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("nonexistent")
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(Collections.emptyList());

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("sourceTenant와 targetTenant 조합으로 필터링하여 조회한다")
        void returnsHistory_filteredBySourceAndTargetTenant() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-200")
                    .transactionType("CROSS_TENANT")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C010")
                    .startedAt(java.time.LocalDateTime.of(2025, 3, 15, 14, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 3, 15, 14, 5))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));
            when(sagaStepLogMapper.selectBySagaId("saga-200")).thenReturn(Collections.emptyList());

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getSourceTenant()).isEqualTo("tenantA");
            assertThat(result.get(0).getTargetTenant()).isEqualTo("tenantB");
            verify(sagaTransactionMapper).selectByQuery(query);
        }

        @Test
        @DisplayName("contractId로 필터링하여 특정 계약의 이력을 조회한다")
        void returnsHistory_filteredByContractId() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .contractId("C050")
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-300")
                    .transactionType("COMMON_SCHEMA")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C050")
                    .startedAt(java.time.LocalDateTime.of(2025, 4, 1, 10, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 4, 1, 10, 2))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));
            when(sagaStepLogMapper.selectBySagaId("saga-300")).thenReturn(Collections.emptyList());

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getContractId()).isEqualTo("C050");
            assertThat(result.get(0).getTransactionType()).isEqualTo("COMMON_SCHEMA");
        }

        @Test
        @DisplayName("status로 필터링하여 특정 상태의 이력만 조회한다")
        void returnsHistory_filteredByStatus() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .status(SagaStatus.MANUAL_RECOVERY_REQUIRED)
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-400")
                    .transactionType("CROSS_TENANT")
                    .status("MANUAL_RECOVERY_REQUIRED")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantC")
                    .contractId("C070")
                    .startedAt(java.time.LocalDateTime.of(2025, 5, 10, 8, 0))
                    .errorMessage("보상 트랜잭션 3회 연속 실패")
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));
            when(sagaStepLogMapper.selectBySagaId("saga-400")).thenReturn(Collections.emptyList());

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getStatus()).isEqualTo(SagaStatus.MANUAL_RECOVERY_REQUIRED);
            assertThat(result.get(0).getCompletedAt()).isNull();
        }

        @Test
        @DisplayName("날짜 범위로 필터링하여 해당 기간의 이력을 조회한다")
        void returnsHistory_filteredByDateRange() {
            java.time.LocalDateTime from = java.time.LocalDateTime.of(2025, 1, 1, 0, 0);
            java.time.LocalDateTime to = java.time.LocalDateTime.of(2025, 6, 30, 23, 59);
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .fromDate(from)
                    .toDate(to)
                    .build();

            SagaTransactionEntity txn1 = SagaTransactionEntity.builder()
                    .sagaId("saga-500")
                    .transactionType("CROSS_TENANT")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .startedAt(java.time.LocalDateTime.of(2025, 3, 1, 12, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 3, 1, 12, 5))
                    .build();
            SagaTransactionEntity txn2 = SagaTransactionEntity.builder()
                    .sagaId("saga-501")
                    .transactionType("COMMON_SCHEMA")
                    .status("COMPENSATED")
                    .sourceTenant("tenantB")
                    .targetTenant("tenantA")
                    .startedAt(java.time.LocalDateTime.of(2025, 5, 20, 15, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 5, 20, 15, 10))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn1, txn2));
            when(sagaStepLogMapper.selectBySagaId("saga-500")).thenReturn(Collections.emptyList());
            when(sagaStepLogMapper.selectBySagaId("saga-501")).thenReturn(Collections.emptyList());

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(2);
            assertThat(result.get(0).getSagaId()).isEqualTo("saga-500");
            assertThat(result.get(1).getSagaId()).isEqualTo("saga-501");
        }

        @Test
        @DisplayName("여러 조건을 조합하여 이력을 조회한다")
        void returnsHistory_filteredByMultipleCriteria() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C090")
                    .status(SagaStatus.SUCCESS)
                    .fromDate(java.time.LocalDateTime.of(2025, 1, 1, 0, 0))
                    .toDate(java.time.LocalDateTime.of(2025, 12, 31, 23, 59))
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-600")
                    .transactionType("CROSS_TENANT")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C090")
                    .startedAt(java.time.LocalDateTime.of(2025, 7, 1, 10, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 7, 1, 10, 3))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));

            SagaStepLogEntity step = SagaStepLogEntity.builder()
                    .stepLogId(10L)
                    .sagaId("saga-600")
                    .stepName("대상 테넌트 변경")
                    .stepOrder(1)
                    .targetTenant("tenantB")
                    .status("SUCCESS")
                    .build();
            when(sagaStepLogMapper.selectBySagaId("saga-600")).thenReturn(List.of(step));

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            TransactionHistory history = result.get(0);
            assertThat(history.getSourceTenant()).isEqualTo("tenantA");
            assertThat(history.getTargetTenant()).isEqualTo("tenantB");
            assertThat(history.getContractId()).isEqualTo("C090");
            assertThat(history.getStatus()).isEqualTo(SagaStatus.SUCCESS);
            assertThat(history.getSteps()).hasSize(1);
        }

        @Test
        @DisplayName("mapper가 null을 반환하면 빈 리스트를 반환한다")
        void returnsEmptyList_whenMapperReturnsNull() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("tenantX")
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(null);

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Step 로그가 null이면 빈 steps 리스트를 반환한다")
        void returnsEmptySteps_whenStepLogsAreNull() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .sourceTenant("tenantA")
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-700")
                    .transactionType("CROSS_TENANT")
                    .status("SUCCESS")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .startedAt(java.time.LocalDateTime.of(2025, 8, 1, 9, 0))
                    .completedAt(java.time.LocalDateTime.of(2025, 8, 1, 9, 1))
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));
            when(sagaStepLogMapper.selectBySagaId("saga-700")).thenReturn(null);

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getSteps()).isEmpty();
        }

        @Test
        @DisplayName("errorMessage가 있는 트랜잭션의 이력을 정확히 반환한다")
        void returnsHistory_withErrorMessage() {
            TransactionHistoryQuery query = TransactionHistoryQuery.builder()
                    .status(SagaStatus.FAILED)
                    .build();

            SagaTransactionEntity txn = SagaTransactionEntity.builder()
                    .sagaId("saga-800")
                    .transactionType("CROSS_TENANT")
                    .status("FAILED")
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C100")
                    .startedAt(java.time.LocalDateTime.of(2025, 9, 1, 11, 0))
                    .errorMessage("원본 테넌트 DB 연결 실패")
                    .build();
            when(sagaTransactionMapper.selectByQuery(query)).thenReturn(List.of(txn));

            SagaStepLogEntity failedStep = SagaStepLogEntity.builder()
                    .stepLogId(20L)
                    .sagaId("saga-800")
                    .stepName("원본 테넌트 변경")
                    .stepOrder(2)
                    .targetTenant("tenantA")
                    .status("FAILED")
                    .errorMessage("Connection timeout")
                    .build();
            when(sagaStepLogMapper.selectBySagaId("saga-800")).thenReturn(List.of(failedStep));

            List<TransactionHistory> result = coordinator.getTransactionHistory(query);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getStatus()).isEqualTo(SagaStatus.FAILED);
            assertThat(result.get(0).getSteps()).hasSize(1);
            assertThat(result.get(0).getSteps().get(0).getErrorMessage()).isEqualTo("Connection timeout");
        }
    }
}
