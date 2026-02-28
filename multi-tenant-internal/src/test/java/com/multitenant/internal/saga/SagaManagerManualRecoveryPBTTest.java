package com.multitenant.internal.saga;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import net.jqwik.api.*;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.StepResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.ManualRecoveryNotification;
import com.multitenant.internal.notification.OperatorNotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Property 12: 보상 실패 시 수동 복구 전환
 * <p>
 * 임의의 보상 트랜잭션 3회 연속 실패 시:
 * 1) MANUAL_RECOVERY_REQUIRED 상태로 전환
 * 2) 운영자 알림 발송
 * 3) 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터) 제공
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 Step 수(2~5)를 생성하고, failAtIndex번째 Step에서 정방향 액션이 실패한다
 * - failAtIndex 이전의 Step들은 성공하며, 그 중 compensationFailStepIndex번째 Step의
 *   보상 액션이 3회 연속 실패하도록 설정한다
 * - SAGA 실행 후 MANUAL_RECOVERY_REQUIRED 상태 전환, 운영자 알림 발송, 복구 정보 제공을 검증한다
 * </p>
 * <b>Validates: Requirements 3.10, 6.2, 6.4</b>
 */
@Tag("Feature: multi-tenant-poc, Property 12: 보상 실패 시 수동 복구 전환")
class SagaManagerManualRecoveryPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tenantIds() {
        return Arbitraries.of("tenantA", "tenantB", "tenantC", "tenantD");
    }

    @Provide
    Arbitrary<String> transactionTypes() {
        return Arbitraries.of("CROSS_TENANT", "COMMON_SCHEMA");
    }

    @Provide
    Arbitrary<String> contractIds() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(8)
                .map(s -> "C" + s.toUpperCase());
    }

    @Provide
    Arbitrary<String> stepNames() {
        return Arbitraries.of(
                "대상테넌트변경", "원본테넌트변경", "공통스키마변경",
                "테넌트스키마변경", "REST-API호출", "로컬DB변경",
                "빌링데이터변경", "수납처리", "계약정보변경"
        );
    }

    /**
     * 보상 실패 시나리오를 생성한다.
     * <p>
     * - totalSteps: 전체 Step 수 (2~5)
     * - failAtIndex: 정방향 액션이 실패하는 Step 인덱스 (1 ~ totalSteps-1, 최소 1개 성공)
     * - compensationFailStepIndex: 보상 액션이 3회 연속 실패하는 Step 인덱스
     *   (0 ~ failAtIndex-1, 즉 완료된 Step 중 하나)
     * </p>
     */
    @Provide
    Arbitrary<ManualRecoveryScenario> manualRecoveryScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                transactionTypes(),
                contractIds(),
                Arbitraries.integers().between(2, 5)
        ).flatAs((source, target, txType, contractId, totalSteps) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;

            return Combinators.combine(
                    stepNames().list().ofSize(totalSteps),
                    Arbitraries.integers().between(1, totalSteps - 1)
            ).flatAs((names, failAtIndex) -> {
                // compensationFailStepIndex: 0 ~ failAtIndex-1 (완료된 Step 중 하나)
                return Arbitraries.integers().between(0, failAtIndex - 1)
                        .map(compFailIdx -> {
                            List<String> uniqueNames = makeUnique(names);
                            return new ManualRecoveryScenario(
                                    source, finalTarget, txType, contractId,
                                    uniqueNames, totalSteps, failAtIndex, compFailIdx
                            );
                        });
            });
        });
    }

    record ManualRecoveryScenario(
            String sourceTenant,
            String targetTenant,
            String transactionType,
            String contractId,
            List<String> stepNames,
            int totalSteps,
            int failAtIndex,
            int compensationFailStepIndex
    ) {}

    private static List<String> makeUnique(List<String> items) {
        List<String> result = new ArrayList<>();
        var seen = new java.util.HashSet<String>();
        int suffix = 1;
        for (String item : items) {
            String unique = item;
            while (seen.contains(unique)) {
                unique = item + "_" + suffix++;
            }
            seen.add(unique);
            result.add(unique);
        }
        return result;
    }

    // ── Property Test ──

    /**
     * Property 12: 보상 실패 시 수동 복구 전환
     * <p>
     * 임의의 보상 트랜잭션이 3회 연속 실패하면:
     * 1) 해당 트랜잭션은 MANUAL_RECOVERY_REQUIRED 상태로 전환된다
     * 2) 운영자 알림이 발송된다
     * 3) 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터)가 제공된다
     * </p>
     * <b>Validates: Requirements 3.10, 6.2, 6.4</b>
     */
    @Property(tries = 100)
    void compensationFailure3ConsecutiveTimesShouldTransitionToManualRecovery(
            @ForAll("manualRecoveryScenarios") ManualRecoveryScenario scenario
    ) {
        // Mock dependencies
        SagaTransactionMapper sagaTransactionMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper sagaStepLogMapper = mock(SagaStepLogMapper.class);
        OperatorNotificationService notificationService = mock(OperatorNotificationService.class);
        SagaManagerImpl sagaManager = new SagaManagerImpl(
                sagaTransactionMapper, sagaStepLogMapper, notificationService);

        // Track compensation attempt counts per step
        List<AtomicInteger> compensationAttemptCounts = new ArrayList<>();

        // Build steps
        List<SagaStep> steps = new ArrayList<>();
        for (int i = 0; i < scenario.totalSteps(); i++) {
            AtomicInteger compAttemptCount = new AtomicInteger(0);
            compensationAttemptCounts.add(compAttemptCount);

            if (i == scenario.failAtIndex()) {
                // This step's forward action fails → triggers compensation
                steps.add(SagaStep.builder()
                        .stepName(scenario.stepNames().get(i))
                        .targetTenant(i % 2 == 0 ? scenario.sourceTenant() : scenario.targetTenant())
                        .action(params -> {
                            throw new RuntimeException("정방향 액션 실패: " + scenario.stepNames().get(scenario.failAtIndex()));
                        })
                        .compensationAction(params -> Map.of())
                        .parameters(Map.of())
                        .build());
            } else if (i == scenario.compensationFailStepIndex()) {
                // This step succeeds forward, but compensation always fails (3 consecutive times)
                steps.add(SagaStep.builder()
                        .stepName(scenario.stepNames().get(i))
                        .targetTenant(i % 2 == 0 ? scenario.sourceTenant() : scenario.targetTenant())
                        .action(params -> Map.of("result", "success"))
                        .compensationAction(params -> {
                            compAttemptCount.incrementAndGet();
                            throw new RuntimeException("보상 트랜잭션 실패: " + scenario.stepNames().get(scenario.compensationFailStepIndex()));
                        })
                        .parameters(Map.of())
                        .build());
            } else {
                // Normal step: succeeds forward, compensation succeeds
                steps.add(SagaStep.builder()
                        .stepName(scenario.stepNames().get(i))
                        .targetTenant(i % 2 == 0 ? scenario.sourceTenant() : scenario.targetTenant())
                        .action(params -> Map.of("result", "success"))
                        .compensationAction(params -> {
                            compAttemptCount.incrementAndGet();
                            return Map.of("compensated", "true");
                        })
                        .parameters(Map.of())
                        .build());
            }
        }

        String sagaId = "saga-manual-recovery-pbt-" + System.nanoTime();
        SagaDefinition definition = SagaDefinition.builder()
                .sagaId(sagaId)
                .transactionType(scenario.transactionType())
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .steps(steps)
                .build();

        // Execute SAGA
        SagaResult result = sagaManager.execute(definition);

        // ── Assertions ──

        // 1. SAGA should transition to MANUAL_RECOVERY_REQUIRED
        assertThat(result.getStatus())
                .as("SAGA should be MANUAL_RECOVERY_REQUIRED when compensation fails 3 consecutive times. " +
                    "Scenario: totalSteps=%d, failAtIndex=%d, compensationFailStepIndex=%d",
                    scenario.totalSteps(), scenario.failAtIndex(), scenario.compensationFailStepIndex())
                .isEqualTo(SagaStatus.MANUAL_RECOVERY_REQUIRED);

        // 2. The compensation-failing step should have been attempted exactly 3 times
        assertThat(compensationAttemptCounts.get(scenario.compensationFailStepIndex()).get())
                .as("Compensation for step [%s] should be attempted exactly 3 times",
                    scenario.stepNames().get(scenario.compensationFailStepIndex()))
                .isEqualTo(3);

        // 3. Operator notification should have been sent exactly once
        verify(notificationService, times(1))
                .notifyManualRecoveryRequired(any(ManualRecoveryNotification.class));

        // 4. Verify recovery information is provided in the notification
        var notificationCaptor = org.mockito.ArgumentCaptor.forClass(ManualRecoveryNotification.class);
        verify(notificationService).notifyManualRecoveryRequired(notificationCaptor.capture());
        ManualRecoveryNotification notification = notificationCaptor.getValue();

        // 4a. Transaction ID (sagaId) is provided
        assertThat(notification.getSagaId())
                .as("Notification should contain the SAGA transaction ID")
                .isEqualTo(sagaId);

        // 4b. Failed step name is provided
        assertThat(notification.getFailedStepName())
                .as("Notification should contain the failed step name")
                .isNotBlank();

        // 4c. Transaction type is provided
        assertThat(notification.getTransactionType())
                .as("Notification should contain the transaction type")
                .isEqualTo(scenario.transactionType());

        // 4d. Source and target tenant info is provided
        assertThat(notification.getSourceTenant())
                .as("Notification should contain source tenant")
                .isEqualTo(scenario.sourceTenant());
        assertThat(notification.getTargetTenant())
                .as("Notification should contain target tenant")
                .isEqualTo(scenario.targetTenant());

        // 4e. Contract ID is provided
        assertThat(notification.getContractId())
                .as("Notification should contain contract ID")
                .isEqualTo(scenario.contractId());

        // 4f. Error message is provided
        assertThat(notification.getErrorMessage())
                .as("Notification should contain error message")
                .isNotBlank();

        // 4g. Occurrence time is provided
        assertThat(notification.getOccurredAt())
                .as("Notification should contain occurrence time")
                .isNotNull();

        // 5. The SAGA result should contain an error message
        assertThat(result.getErrorMessage())
                .as("SAGA result should contain an error message referencing the failing step")
                .isNotBlank();

        // 6. The failing forward step should have FAILED status in step results
        assertThat(result.getStepResults())
                .as("Step results should contain the failed forward step")
                .anyMatch(sr -> sr.getStepName().equals(scenario.stepNames().get(scenario.failAtIndex()))
                        && "FAILED".equals(sr.getStatus()));

        // 7. The compensation-failing step should have COMPENSATION_FAILED status
        assertThat(result.getStepResults())
                .as("Step results should contain the compensation-failed step")
                .anyMatch(sr -> sr.getStepName().equals(
                        scenario.stepNames().get(scenario.compensationFailStepIndex()))
                        && "COMPENSATION_FAILED".equals(sr.getStatus()));

        // 8. Transaction status should be recorded as MANUAL_RECOVERY_REQUIRED
        verify(sagaTransactionMapper).updateStatus(
                eq(sagaId), eq("MANUAL_RECOVERY_REQUIRED"), anyString());
    }
}
