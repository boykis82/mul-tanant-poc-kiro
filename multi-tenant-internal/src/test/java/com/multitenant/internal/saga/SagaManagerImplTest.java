package com.multitenant.internal.saga;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.entity.SagaStepLogEntity;
import com.multitenant.internal.entity.SagaTransactionEntity;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.ManualRecoveryNotification;
import com.multitenant.internal.notification.OperatorNotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SagaManagerImplTest {

    @Mock
    private SagaTransactionMapper sagaTransactionMapper;
    @Mock
    private SagaStepLogMapper sagaStepLogMapper;
    @Mock
    private OperatorNotificationService operatorNotificationService;

    private SagaManagerImpl sagaManager;

    @BeforeEach
    void setUp() {
        sagaManager = new SagaManagerImpl(sagaTransactionMapper, sagaStepLogMapper, operatorNotificationService);
    }

    // ── 정상 흐름 ──

    @Test
    @DisplayName("execute: 모든 Step이 성공하면 SUCCESS 상태를 반환한다")
    void execute_allStepsSuccess_returnsSuccess() {
        SagaAction successAction = params -> Map.of("result", "ok");

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-001")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C001")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-대상테넌트변경")
                                .targetTenant("tenantB")
                                .action(successAction)
                                .compensationAction(successAction)
                                .parameters(Map.of("key", "value"))
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-원본테넌트변경")
                                .targetTenant("tenantA")
                                .action(successAction)
                                .compensationAction(successAction)
                                .parameters(Map.of("key", "value"))
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getSagaId()).isEqualTo("saga-001");
        assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
        assertThat(result.getStepResults()).hasSize(2);
        assertThat(result.getStepResults().get(0).getStatus()).isEqualTo("SUCCESS");
        assertThat(result.getStepResults().get(1).getStatus()).isEqualTo("SUCCESS");
        assertThat(result.getErrorMessage()).isNull();

        // 트랜잭션 상태 기록 확인: STARTED → IN_PROGRESS → SUCCESS
        verify(sagaTransactionMapper).insert(any(SagaTransactionEntity.class));
        verify(sagaTransactionMapper).updateStatus("saga-001", "IN_PROGRESS", null);
        verify(sagaTransactionMapper).updateStatus("saga-001", "SUCCESS", null);

        // Step 로그 기록 확인
        verify(sagaStepLogMapper, times(2)).insert(any(SagaStepLogEntity.class));
    }

    @Test
    @DisplayName("execute: 단일 Step SAGA가 정상 수행된다")
    void execute_singleStep_success() {
        SagaAction successAction = params -> Map.of("result", "ok");

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-002")
                .transactionType("COMMON_SCHEMA")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("공통스키마변경")
                                .targetTenant("common")
                                .action(successAction)
                                .compensationAction(successAction)
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
        assertThat(result.getStepResults()).hasSize(1);
        assertThat(result.getStepResults().get(0).getStepName()).isEqualTo("공통스키마변경");
    }

    @Test
    @DisplayName("execute: sagaId가 없으면 자동 생성된다")
    void execute_noSagaId_autoGenerated() {
        SagaAction successAction = params -> Map.of();

        SagaDefinition definition = SagaDefinition.builder()
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(successAction)
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getSagaId()).isNotNull().isNotEmpty();
        assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
    }

    // ── Step 실패 및 보상 트랜잭션 ──

    @Test
    @DisplayName("execute: Step 실패 시 이미 완료된 Step의 역순으로 보상 트랜잭션을 실행한다")
    void execute_stepFailure_compensatesInReverseOrder() {
        SagaAction successAction = params -> Map.of("result", "ok");
        SagaAction failAction = params -> { throw new RuntimeException("Step2 실패"); };
        SagaAction compensationAction = params -> Map.of("compensated", true);

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-003")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-대상테넌트")
                                .targetTenant("tenantB")
                                .action(successAction)
                                .compensationAction(compensationAction)
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-원본테넌트")
                                .targetTenant("tenantA")
                                .action(failAction)
                                .compensationAction(compensationAction)
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
        assertThat(result.getErrorMessage()).contains("Step2 실패");
        assertThat(result.getStepResults()).hasSize(2);
        assertThat(result.getStepResults().get(0).getStatus()).isEqualTo("COMPENSATED");
        assertThat(result.getStepResults().get(1).getStatus()).isEqualTo("FAILED");

        // 트랜잭션 상태: STARTED → IN_PROGRESS → COMPENSATED
        verify(sagaTransactionMapper).updateStatus("saga-003", "COMPENSATED",
                "Step [Step2-원본테넌트] 실패: Step2 실패");
    }

    @Test
    @DisplayName("execute: 3개 Step 중 3번째 실패 시 2번째→1번째 순서로 보상한다")
    void execute_thirdStepFails_compensatesSecondThenFirst() {
        SagaAction successAction = params -> Map.of();
        SagaAction failAction = params -> { throw new RuntimeException("Step3 오류"); };

        // 보상 호출 순서 추적
        java.util.concurrent.atomic.AtomicInteger compensationOrder =
                new java.util.concurrent.atomic.AtomicInteger(0);
        int[] step1CompOrder = new int[1];
        int[] step2CompOrder = new int[1];

        SagaAction comp1 = params -> {
            step1CompOrder[0] = compensationOrder.incrementAndGet();
            return Map.of();
        };
        SagaAction comp2 = params -> {
            step2CompOrder[0] = compensationOrder.incrementAndGet();
            return Map.of();
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-004")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder().stepName("Step1").targetTenant("tenantB")
                                .action(successAction).compensationAction(comp1)
                                .parameters(Map.of()).build(),
                        SagaStep.builder().stepName("Step2").targetTenant("tenantA")
                                .action(successAction).compensationAction(comp2)
                                .parameters(Map.of()).build(),
                        SagaStep.builder().stepName("Step3").targetTenant("common")
                                .action(failAction).compensationAction(successAction)
                                .parameters(Map.of()).build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
        // Step2 보상이 Step1 보상보다 먼저 실행 (역순)
        assertThat(step2CompOrder[0]).isEqualTo(1);
        assertThat(step1CompOrder[0]).isEqualTo(2);
    }

    @Test
    @DisplayName("execute: 첫 번째 Step 실패 시 보상 대상이 없어 COMPENSATED를 반환한다")
    void execute_firstStepFails_noCompensationNeeded() {
        SagaAction failAction = params -> { throw new RuntimeException("첫 Step 실패"); };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-005")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
        assertThat(result.getStepResults()).hasSize(1);
        assertThat(result.getStepResults().get(0).getStatus()).isEqualTo("FAILED");
    }

    // ── RetryPolicy 재시도 ──

    @Test
    @DisplayName("execute: RetryPolicy에 따라 최대 3회 재시도 후 성공한다")
    void execute_retryPolicy_succeedsAfterRetries() {
        java.util.concurrent.atomic.AtomicInteger callCount =
                new java.util.concurrent.atomic.AtomicInteger(0);

        SagaAction retryAction = params -> {
            int count = callCount.incrementAndGet();
            if (count < 3) {
                throw new RuntimeException("일시적 오류 (시도 " + count + ")");
            }
            return Map.of("result", "ok");
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-006")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("REST-API-호출")
                                .targetTenant("tenantA")
                                .action(retryAction)
                                .compensationAction(params -> Map.of())
                                .retryPolicy(RetryPolicy.builder()
                                        .maxRetries(3)
                                        .retryDelayMillis(0)
                                        .retryEnabled(true)
                                        .build())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);
        assertThat(callCount.get()).isEqualTo(3); // 2번 실패 + 1번 성공
    }

    @Test
    @DisplayName("execute: RetryPolicy 최대 재시도 후에도 실패하면 보상 트랜잭션을 실행한다")
    void execute_retryPolicy_allRetriesFail_compensates() {
        SagaAction alwaysFailAction = params -> {
            throw new RuntimeException("API 호출 실패");
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-007")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-로컬변경")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-REST-API")
                                .targetTenant("tenantA")
                                .action(alwaysFailAction)
                                .compensationAction(params -> Map.of())
                                .retryPolicy(RetryPolicy.builder()
                                        .maxRetries(3)
                                        .retryDelayMillis(0)
                                        .retryEnabled(true)
                                        .build())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
        assertThat(result.getErrorMessage()).contains("API 호출 실패");
    }

    @Test
    @DisplayName("execute: RetryPolicy가 없으면 재시도 없이 즉시 실패한다")
    void execute_noRetryPolicy_failsImmediately() {
        java.util.concurrent.atomic.AtomicInteger callCount =
                new java.util.concurrent.atomic.AtomicInteger(0);

        SagaAction failAction = params -> {
            callCount.incrementAndGet();
            throw new RuntimeException("즉시 실패");
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-008")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
        assertThat(callCount.get()).isEqualTo(1); // 재시도 없이 1회만 호출
    }

    // ── 보상 트랜잭션 실패 → MANUAL_RECOVERY_REQUIRED ──

    @Test
    @DisplayName("execute: 보상 트랜잭션 3회 연속 실패 시 MANUAL_RECOVERY_REQUIRED로 전환한다")
    void execute_compensationFails3Times_manualRecoveryRequired() {
        SagaAction failAction = params -> { throw new RuntimeException("Step 실패"); };
        SagaAction compensationFail = params -> {
            throw new RuntimeException("보상 실패");
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-009")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-로컬변경")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .compensationAction(compensationFail)
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-실패")
                                .targetTenant("tenantA")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.MANUAL_RECOVERY_REQUIRED);

        // 트랜잭션 상태가 MANUAL_RECOVERY_REQUIRED로 기록됨
        verify(sagaTransactionMapper).updateStatus(eq("saga-009"),
                eq("MANUAL_RECOVERY_REQUIRED"), anyString());
    }

    @Test
    @DisplayName("execute: MANUAL_RECOVERY_REQUIRED 전환 시 운영자 알림이 발송된다")
    void execute_manualRecoveryRequired_sendsOperatorNotification() {
        SagaAction failAction = params -> { throw new RuntimeException("Step 실패"); };
        SagaAction compensationFail = params -> {
            throw new RuntimeException("보상 실패");
        };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-notify-001")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C-100")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-로컬변경")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .compensationAction(compensationFail)
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-실패")
                                .targetTenant("tenantA")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.MANUAL_RECOVERY_REQUIRED);

        // 운영자 알림이 발송되었는지 확인
        verify(operatorNotificationService).notifyManualRecoveryRequired(
                argThat(notification ->
                        "saga-notify-001".equals(notification.getSagaId())
                        && "CROSS_TENANT".equals(notification.getTransactionType())
                        && "tenantA".equals(notification.getSourceTenant())
                        && "tenantB".equals(notification.getTargetTenant())
                        && "C-100".equals(notification.getContractId())
                        && "Step2-실패".equals(notification.getFailedStepName())
                        && notification.getErrorMessage() != null
                        && notification.getOccurredAt() != null
                ));
    }

    @Test
    @DisplayName("execute: 보상 성공(COMPENSATED) 시 운영자 알림이 발송되지 않는다")
    void execute_compensated_noNotification() {
        SagaAction failAction = params -> { throw new RuntimeException("Step 실패"); };
        SagaAction compensationSuccess = params -> Map.of("compensated", true);

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-notify-002")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .compensationAction(compensationSuccess)
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2")
                                .targetTenant("tenantA")
                                .action(failAction)
                                .compensationAction(compensationSuccess)
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);

        // 운영자 알림이 발송되지 않아야 함
        verify(operatorNotificationService, never()).notifyManualRecoveryRequired(any());
    }

    // ── 상태 기록 검증 ──

    @Test
    @DisplayName("execute: 모든 트랜잭션 상태 전이가 기록된다 (STARTED → IN_PROGRESS → SUCCESS)")
    void execute_allStatusTransitionsRecorded_success() {
        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-010")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        sagaManager.execute(definition);

        // STARTED (insert) → IN_PROGRESS → SUCCESS
        verify(sagaTransactionMapper).insert(argThat(entity ->
                "STARTED".equals(entity.getStatus())));
        verify(sagaTransactionMapper).updateStatus("saga-010", "IN_PROGRESS", null);
        verify(sagaTransactionMapper).updateStatus("saga-010", "SUCCESS", null);
    }

    @Test
    @DisplayName("execute: Step 로그에 PENDING → EXECUTING → SUCCESS 상태가 기록된다")
    void execute_stepLogStatusTransitions_success() {
        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-011")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        sagaManager.execute(definition);

        // Step 로그 insert (stepName 확인 - 엔티티는 이후 상태 변경으로 mutate됨)
        verify(sagaStepLogMapper).insert(argThat(entity ->
                "Step1".equals(entity.getStepName()) && "saga-011".equals(entity.getSagaId())));

        // EXECUTING → SUCCESS
        verify(sagaStepLogMapper).updateStatus(anyLong(), eq("EXECUTING"), eq(0), eq(null));
        verify(sagaStepLogMapper).updateStatus(anyLong(), eq("SUCCESS"), eq(0), eq(null));
    }

    @Test
    @DisplayName("execute: 실패 시 Step 로그에 FAILED 상태가 기록된다")
    void execute_stepLogStatusTransitions_failure() {
        SagaAction failAction = params -> { throw new RuntimeException("오류 발생"); };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-012")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1")
                                .targetTenant("tenantB")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        sagaManager.execute(definition);

        // FAILED 상태 기록 (retryCount=1: attempt 0에서 실패 후 setRetryCount(0+1))
        verify(sagaStepLogMapper).updateStatus(anyLong(), eq("FAILED"), eq(1), eq("오류 발생"));
    }

    // ── getStatus ──

    @Test
    @DisplayName("getStatus: 존재하는 SAGA의 상태를 반환한다")
    void getStatus_existingSaga_returnsStatus() {
        SagaTransactionEntity entity = SagaTransactionEntity.builder()
                .sagaId("saga-100")
                .status("SUCCESS")
                .build();
        when(sagaTransactionMapper.selectById("saga-100")).thenReturn(entity);

        SagaStatus status = sagaManager.getStatus("saga-100");

        assertThat(status).isEqualTo(SagaStatus.SUCCESS);
    }

    @Test
    @DisplayName("getStatus: 존재하지 않는 SAGA는 null을 반환한다")
    void getStatus_nonExistingSaga_returnsNull() {
        when(sagaTransactionMapper.selectById("non-existent")).thenReturn(null);

        SagaStatus status = sagaManager.getStatus("non-existent");

        assertThat(status).isNull();
    }

    // ── 보상 액션 미정의 ──

    @Test
    @DisplayName("execute: 보상 액션이 없는 Step은 보상 시 건너뛴다")
    void execute_noCompensationAction_skipped() {
        SagaAction failAction = params -> { throw new RuntimeException("실패"); };

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-013")
                .transactionType("CROSS_TENANT")
                .sourceTenant("tenantA")
                .steps(List.of(
                        SagaStep.builder()
                                .stepName("Step1-보상없음")
                                .targetTenant("tenantB")
                                .action(params -> Map.of())
                                .compensationAction(null) // 보상 액션 없음
                                .parameters(Map.of())
                                .build(),
                        SagaStep.builder()
                                .stepName("Step2-실패")
                                .targetTenant("tenantA")
                                .action(failAction)
                                .compensationAction(params -> Map.of())
                                .parameters(Map.of())
                                .build()
                ))
                .build();

        SagaResult result = sagaManager.execute(definition);

        // 보상 액션이 없어도 COMPENSATED로 처리됨 (건너뜀)
        assertThat(result.getStatus()).isEqualTo(SagaStatus.COMPENSATED);
    }
}
