package com.multitenant.core.commonschema;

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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestClient;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.api.model.CommonSchemaSagaRequest;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.StepResult;
import com.multitenant.api.model.TenantOperation;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.saga.SagaDefinition;
import com.multitenant.internal.saga.SagaManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CommonSchemaProcessorTest {

    @Mock
    private TenantDataSourceManager tenantDataSourceManager;
    @Mock
    private SagaManager sagaManager;
    @Mock
    private RestClient.Builder restClientBuilder;
    @Mock
    private RestClient restClient;
    @Mock
    private SqlSessionFactory tenantSqlSessionFactory;
    @Mock
    private SqlSession sqlSession;

    private CommonSchemaProcessor processor;

    @BeforeEach
    void setUp() {
        when(restClientBuilder.build()).thenReturn(restClient);
        processor = new CommonSchemaProcessor(
                tenantDataSourceManager, sagaManager, restClientBuilder);
    }

    private CommonSchemaRequest createRequest() {
        return CommonSchemaRequest.builder()
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C001")
                .operationType("PAYMENT")
                .parameters(Map.of("amount", 10000, "paymentMethod", "CARD"))
                .build();
    }

    private CommonSchemaSagaRequest createSagaRequest(String option) {
        TenantOperation tenantOp = TenantOperation.builder()
                .targetTenant("tenantA")
                .operationName("updateBalance")
                .parameters(Map.of("amount", 10000))
                .compensationOperation(TenantOperation.builder()
                        .targetTenant("tenantA")
                        .operationName("rollbackBalance")
                        .parameters(Map.of("amount", 10000))
                        .build())
                .build();

        return CommonSchemaSagaRequest.builder()
                .commonSchemaRequest(createRequest())
                .tenantOperations(List.of(tenantOp))
                .implementationOption(option)
                .build();
    }

    @Nested
    @DisplayName("processSingleTransaction 테스트")
    class ProcessSingleTransactionTests {

        @Test
        @DisplayName("정상 처리 시 성공 결과를 반환한다")
        void shouldReturnSuccessOnNormalProcessing() {
            CommonSchemaRequest request = createRequest();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(eq("commonSchema.PAYMENT"), any(Map.class))).thenReturn(3);

            CommonSchemaResult result = processor.processSingleTransaction(request);

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getRecordCount()).isEqualTo(3);
            assertThat(result.getOperationType()).isEqualTo("PAYMENT");
            assertThat(result.getErrorMessage()).isNull();
            verify(sqlSession).commit();
            verify(sqlSession).close();
        }

        @Test
        @DisplayName("파라미터에 원본/대상 테넌트 데이터 출처가 기록된다")
        @SuppressWarnings("unchecked")
        void shouldRecordSourceAndTargetTenantOrigin() {
            CommonSchemaRequest request = createRequest();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(anyString(), any(Map.class))).thenReturn(1);

            processor.processSingleTransaction(request);

            ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
            verify(sqlSession).update(eq("commonSchema.PAYMENT"), paramsCaptor.capture());

            Map<String, Object> params = paramsCaptor.getValue();
            assertThat(params).containsEntry("sourceTenant", "tenantA");
            assertThat(params).containsEntry("targetTenant", "tenantB");
            assertThat(params).containsEntry("dataOriginSource", "tenantA");
            assertThat(params).containsEntry("dataOriginTarget", "tenantB");
            assertThat(params).containsEntry("contractId", "C001");
            assertThat(params).containsEntry("operationType", "PAYMENT");
            assertThat(params).containsEntry("amount", 10000);
            assertThat(params).containsEntry("paymentMethod", "CARD");
        }

        @Test
        @DisplayName("오류 발생 시 실패 결과를 반환하고 세션이 닫힌다")
        void shouldReturnFailureAndCloseSessionOnError() {
            CommonSchemaRequest request = createRequest();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(anyString(), any(Map.class)))
                    .thenThrow(new RuntimeException("DB 연결 오류"));

            CommonSchemaResult result = processor.processSingleTransaction(request);

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getRecordCount()).isEqualTo(0);
            assertThat(result.getOperationType()).isEqualTo("PAYMENT");
            assertThat(result.getErrorMessage()).contains("DB 연결 오류");
            verify(sqlSession, never()).commit();
            verify(sqlSession).close();
        }

        @Test
        @DisplayName("null 요청 시 IllegalArgumentException이 발생한다")
        void shouldThrowOnNullRequest() {
            assertThatThrownBy(() -> processor.processSingleTransaction(null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null");
        }

        @Test
        @DisplayName("operationType이 없으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnMissingOperationType() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .build();

            assertThatThrownBy(() -> processor.processSingleTransaction(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("operationType");
        }

        @Test
        @DisplayName("sourceTenant가 없으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnMissingSourceTenant() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("PAYMENT")
                    .build();

            assertThatThrownBy(() -> processor.processSingleTransaction(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sourceTenant");
        }

        @Test
        @DisplayName("targetTenant가 없으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnMissingTargetTenant() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantA")
                    .contractId("C001")
                    .operationType("PAYMENT")
                    .build();

            assertThatThrownBy(() -> processor.processSingleTransaction(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("targetTenant");
        }

        @Test
        @DisplayName("수납 처리(PAYMENT) 정상 흐름 - commit 호출, rollback 미호출, 올바른 결과 반환")
        void paymentShouldCommitAndReturnCorrectResult() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C100")
                    .operationType("PAYMENT")
                    .parameters(Map.of("amount", 50000, "paymentMethod", "CARD"))
                    .build();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(eq("commonSchema.PAYMENT"), any(Map.class))).thenReturn(1);

            CommonSchemaResult result = processor.processSingleTransaction(request);

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getRecordCount()).isEqualTo(1);
            assertThat(result.getOperationType()).isEqualTo("PAYMENT");
            assertThat(result.getErrorMessage()).isNull();
            verify(sqlSession).commit();
            verify(sqlSession, never()).rollback();
            verify(sqlSession).close();
        }

        @Test
        @DisplayName("수납 처리 시 금액 파라미터가 SqlSession에 정확히 전달된다")
        @SuppressWarnings("unchecked")
        void paymentAmountShouldBePassedToSqlSession() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C200")
                    .operationType("PAYMENT")
                    .parameters(Map.of("amount", 99000, "paymentMethod", "TRANSFER", "description", "월정액"))
                    .build();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(anyString(), any(Map.class))).thenReturn(1);

            processor.processSingleTransaction(request);

            ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
            verify(sqlSession).update(eq("commonSchema.PAYMENT"), paramsCaptor.capture());

            Map<String, Object> params = paramsCaptor.getValue();
            assertThat(params).containsEntry("amount", 99000);
            assertThat(params).containsEntry("paymentMethod", "TRANSFER");
            assertThat(params).containsEntry("description", "월정액");
            assertThat(params).containsEntry("contractId", "C200");
        }

        @Test
        @DisplayName("수납 처리 시 출처 정보(dataOriginSource, dataOriginTarget)가 기록된다")
        @SuppressWarnings("unchecked")
        void paymentShouldRecordDataOriginFields() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantX")
                    .targetTenant("tenantY")
                    .contractId("C300")
                    .operationType("PAYMENT")
                    .parameters(Map.of("amount", 30000))
                    .build();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantX")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(anyString(), any(Map.class))).thenReturn(1);

            processor.processSingleTransaction(request);

            ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
            verify(sqlSession).update(eq("commonSchema.PAYMENT"), paramsCaptor.capture());

            Map<String, Object> params = paramsCaptor.getValue();
            assertThat(params).containsEntry("dataOriginSource", "tenantX");
            assertThat(params).containsEntry("dataOriginTarget", "tenantY");
            assertThat(params).containsEntry("sourceTenant", "tenantX");
            assertThat(params).containsEntry("targetTenant", "tenantY");
        }

        @Test
        @DisplayName("수납 처리 시 다양한 결제 수단(CARD, CASH, TRANSFER)을 처리한다")
        @SuppressWarnings("unchecked")
        void paymentShouldHandleVariousPaymentMethods() {
            List<String> paymentMethods = List.of("CARD", "CASH", "TRANSFER");

            for (String method : paymentMethods) {
                // Reset mocks for each iteration
                reset(tenantDataSourceManager, tenantSqlSessionFactory, sqlSession);

                CommonSchemaRequest request = CommonSchemaRequest.builder()
                        .sourceTenant("tenantA")
                        .targetTenant("tenantB")
                        .contractId("C400")
                        .operationType("PAYMENT")
                        .parameters(Map.of("amount", 10000, "paymentMethod", method))
                        .build();
                when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
                when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
                when(sqlSession.update(eq("commonSchema.PAYMENT"), any(Map.class))).thenReturn(1);

                CommonSchemaResult result = processor.processSingleTransaction(request);

                assertThat(result.isSuccess())
                        .as("결제 수단 %s 처리 성공", method)
                        .isTrue();
                assertThat(result.getRecordCount()).isEqualTo(1);

                ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
                verify(sqlSession).update(eq("commonSchema.PAYMENT"), paramsCaptor.capture());
                assertThat(paramsCaptor.getValue())
                        .as("결제 수단 %s가 파라미터에 포함", method)
                        .containsEntry("paymentMethod", method);
            }
        }

        @Test
        @DisplayName("파라미터가 null인 요청도 정상 처리된다")
        void shouldHandleNullParameters() {
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant("tenantA")
                    .targetTenant("tenantB")
                    .contractId("C001")
                    .operationType("BILLING")
                    .build();
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(tenantSqlSessionFactory);
            when(tenantSqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(eq("commonSchema.BILLING"), any(Map.class))).thenReturn(1);

            CommonSchemaResult result = processor.processSingleTransaction(request);

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getRecordCount()).isEqualTo(1);
            assertThat(result.getOperationType()).isEqualTo("BILLING");
        }
    }

    @Nested
    @DisplayName("processWithTenantChanges 테스트")
    class ProcessWithTenantChangesTests {

        @Test
        @DisplayName("REPLICATION 옵션으로 SagaManager에 위임한다")
        void shouldDelegateToSagaManagerWithReplicationOption() {
            CommonSchemaSagaRequest request = createSagaRequest("REPLICATION");
            SagaResult expectedResult = SagaResult.builder()
                    .sagaId("saga-123")
                    .status(SagaStatus.SUCCESS)
                    .stepResults(List.of(
                            StepResult.builder().stepName("공통스키마변경-PAYMENT").status("SUCCESS").build(),
                            StepResult.builder().stepName("테넌트변경-1-updateBalance").status("SUCCESS").build()))
                    .build();
            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(expectedResult);

            SagaResult result = processor.processWithTenantChanges(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
            assertThat(result.getSagaId()).isEqualTo("saga-123");

            ArgumentCaptor<SagaDefinition> defCaptor = ArgumentCaptor.forClass(SagaDefinition.class);
            verify(sagaManager).execute(defCaptor.capture());

            SagaDefinition definition = defCaptor.getValue();
            assertThat(definition.getTransactionType()).isEqualTo("COMMON_SCHEMA");
            assertThat(definition.getSourceTenant()).isEqualTo("tenantA");
            assertThat(definition.getTargetTenant()).isEqualTo("tenantB");
            assertThat(definition.getContractId()).isEqualTo("C001");
            assertThat(definition.getSteps()).hasSize(2);
            // Step 1: 공통 스키마 변경
            assertThat(definition.getSteps().get(0).getStepName()).contains("공통스키마변경");
            assertThat(definition.getSteps().get(0).getRetryPolicy()).isNull();
            // Step 2: 테넌트 변경 (REPLICATION → no retry policy)
            assertThat(definition.getSteps().get(1).getStepName()).contains("테넌트변경");
            assertThat(definition.getSteps().get(1).getRetryPolicy()).isNull();
        }

        @Test
        @DisplayName("REST_API 옵션은 테넌트 Step에 RetryPolicy를 적용한다")
        void shouldApplyRetryPolicyForRestApiOption() {
            CommonSchemaSagaRequest request = createSagaRequest("REST_API");
            SagaResult expectedResult = SagaResult.builder()
                    .sagaId("saga-456")
                    .status(SagaStatus.SUCCESS)
                    .stepResults(Collections.emptyList())
                    .build();
            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(expectedResult);

            SagaResult result = processor.processWithTenantChanges(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);

            ArgumentCaptor<SagaDefinition> defCaptor = ArgumentCaptor.forClass(SagaDefinition.class);
            verify(sagaManager).execute(defCaptor.capture());

            SagaDefinition definition = defCaptor.getValue();
            assertThat(definition.getSteps()).hasSize(2);
            // Step 1: 공통 스키마 변경 (no retry)
            assertThat(definition.getSteps().get(0).getRetryPolicy()).isNull();
            // Step 2: REST API 테넌트 변경 (retry policy 적용)
            assertThat(definition.getSteps().get(1).getRetryPolicy()).isNotNull();
            assertThat(definition.getSteps().get(1).getRetryPolicy().getMaxRetries()).isEqualTo(3);
            assertThat(definition.getSteps().get(1).getRetryPolicy().isRetryEnabled()).isTrue();
        }

        @Test
        @DisplayName("null 요청 시 IllegalArgumentException이 발생한다")
        void shouldThrowOnNullRequest() {
            assertThatThrownBy(() -> processor.processWithTenantChanges(null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null");
        }

        @Test
        @DisplayName("commonSchemaRequest가 없으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnMissingCommonSchemaRequest() {
            CommonSchemaSagaRequest request = CommonSchemaSagaRequest.builder()
                    .tenantOperations(List.of(TenantOperation.builder()
                            .targetTenant("tenantA").operationName("op1").build()))
                    .implementationOption("REPLICATION")
                    .build();

            assertThatThrownBy(() -> processor.processWithTenantChanges(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("commonSchemaRequest");
        }

        @Test
        @DisplayName("tenantOperations가 비어있으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnEmptyTenantOperations() {
            CommonSchemaSagaRequest request = CommonSchemaSagaRequest.builder()
                    .commonSchemaRequest(createRequest())
                    .tenantOperations(Collections.emptyList())
                    .implementationOption("REPLICATION")
                    .build();

            assertThatThrownBy(() -> processor.processWithTenantChanges(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tenantOperations");
        }

        @Test
        @DisplayName("implementationOption이 없으면 IllegalArgumentException이 발생한다")
        void shouldThrowOnMissingImplementationOption() {
            CommonSchemaSagaRequest request = CommonSchemaSagaRequest.builder()
                    .commonSchemaRequest(createRequest())
                    .tenantOperations(List.of(TenantOperation.builder()
                            .targetTenant("tenantA").operationName("op1").build()))
                    .build();

            assertThatThrownBy(() -> processor.processWithTenantChanges(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("implementationOption");
        }

        @Test
        @DisplayName("SAGA 실패 시 적절한 결과를 반환한다")
        void shouldReturnFailureResultOnSagaFailure() {
            CommonSchemaSagaRequest request = createSagaRequest("REPLICATION");
            SagaResult failedResult = SagaResult.builder()
                    .sagaId("saga-fail")
                    .status(SagaStatus.COMPENSATED)
                    .stepResults(List.of(
                            StepResult.builder().stepName("공통스키마변경-PAYMENT").status("SUCCESS").build(),
                            StepResult.builder().stepName("테넌트변경-1-updateBalance")
                                    .status("FAILED").errorMessage("DB 오류").build()))
                    .errorMessage("테넌트 변경 실패로 보상 트랜잭션 실행됨")
                    .build();
            when(sagaManager.execute(any(SagaDefinition.class))).thenReturn(failedResult);

            SagaResult result = processor.processWithTenantChanges(request);

            assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
            assertThat(result.getErrorMessage()).contains("보상 트랜잭션");
        }
    }
}
