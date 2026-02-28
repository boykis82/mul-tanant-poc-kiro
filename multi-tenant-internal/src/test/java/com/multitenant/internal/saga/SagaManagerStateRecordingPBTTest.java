package com.multitenant.internal.saga;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.entity.SagaStepLogEntity;
import com.multitenant.internal.entity.SagaTransactionEntity;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.OperatorNotificationService;

import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Property 19: 트랜잭션 상태 기록 완전성
 * <p>
 * 임의의 크로스테넌트 트랜잭션에 대해 모든 상태 전이가 기록되는지 검증한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 3가지 시나리오(성공, 보상완료, 수동복구필요)를 임의로 생성한다
 * - 각 시나리오에서 sagaTransactionMapper에 기록된 상태 전이 순서를 캡처한다
 * - 트랜잭션 레벨: STARTED → IN_PROGRESS → 최종상태(SUCCESS/COMPENSATED/MANUAL_RECOVERY_REQUIRED)
 * - Step 레벨: 각 Step의 상태 전이(PENDING → EXECUTING → SUCCESS/FAILED 등)가 기록되는지 검증한다
 * </p>
 * <b>Validates: Requirements 6.1</b>
 */
@Tag("Feature: multi-tenant-poc, Property 19: 트랜잭션 상태 기록 완전성")
class SagaManagerStateRecordingPBTTest {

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

    // ── Scenario types ──

    enum OutcomeType { SUCCESS, COMPENSATED, MANUAL_RECOVERY_REQUIRED }

    record StateRecordingScenario(
            String sourceTenant,
            String targetTenant,
            String transactionType,
            String contractId,
            List<String> stepNames,
            int totalSteps,
            OutcomeType expectedOutcome,
            int failAtIndex,
            int compensationFailStepIndex
    ) {}

    @Provide
    Arbitrary<StateRecordingScenario> stateRecordingScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                transactionTypes(),
                contractIds(),
                Arbitraries.integers().between(1, 4),
                Arbitraries.of(OutcomeType.values())
        ).flatAs((source, target, txType, contractId, totalSteps, outcome) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;

            // Adjust totalSteps based on outcome requirements
            int adjustedSteps = outcome == OutcomeType.SUCCESS
                    ? totalSteps
                    : Math.max(2, totalSteps); // failure scenarios need at least 2 steps

            return stepNames().list().ofSize(adjustedSteps).flatMap(names -> {
                List<String> uniqueNames = makeUnique(names);

                if (outcome == OutcomeType.SUCCESS) {
                    return Arbitraries.just(new StateRecordingScenario(
                            source, finalTarget, txType, contractId,
                            uniqueNames, adjustedSteps, outcome, -1, -1
                    ));
                }

                // For failure scenarios, failAtIndex must be >= 1 (at least 1 step succeeds)
                return Arbitraries.integers().between(1, adjustedSteps - 1).flatMap(failIdx -> {
                    if (outcome == OutcomeType.COMPENSATED) {
                        return Arbitraries.just(new StateRecordingScenario(
                                source, finalTarget, txType, contractId,
                                uniqueNames, adjustedSteps, outcome, failIdx, -1
                        ));
                    }
                    // MANUAL_RECOVERY_REQUIRED: pick a compensation-failing step
                    return Arbitraries.integers().between(0, failIdx - 1).map(compFailIdx ->
                            new StateRecordingScenario(
                                    source, finalTarget, txType, contractId,
                                    uniqueNames, adjustedSteps, outcome, failIdx, compFailIdx
                            )
                    );
                });
            });
        });
    }

    // ── Property Test ──

    /**
     * Property 19: 트랜잭션 상태 기록 완전성
     * <p>
     * 임의의 크로스테넌트 트랜잭션에 대해 모든 상태 전이가 기록되는지 검증한다.
     * 트랜잭션 레벨: STARTED → IN_PROGRESS → 최종상태
     * Step 레벨: 각 Step의 상태 전이가 sagaStepLogMapper를 통해 기록된다
     * </p>
     * <b>Validates: Requirements 6.1</b>
     */
    @Property(tries = 100)
    void allStateTransitionsShouldBeRecordedForCrossTenantTransaction(
            @ForAll("stateRecordingScenarios") StateRecordingScenario scenario
    ) {
        // Mock dependencies
        SagaTransactionMapper sagaTransactionMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper sagaStepLogMapper = mock(SagaStepLogMapper.class);
        OperatorNotificationService notificationService = mock(OperatorNotificationService.class);
        SagaManagerImpl sagaManager = new SagaManagerImpl(
                sagaTransactionMapper, sagaStepLogMapper, notificationService);

        // Build steps based on scenario
        List<SagaStep> steps = buildSteps(scenario);

        String sagaId = "saga-state-pbt-" + System.nanoTime();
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

        // ── 1. Verify transaction-level state transitions ──

        // 1a. STARTED status recorded via insert
        ArgumentCaptor<SagaTransactionEntity> insertCaptor =
                ArgumentCaptor.forClass(SagaTransactionEntity.class);
        verify(sagaTransactionMapper).insert(insertCaptor.capture());
        assertThat(insertCaptor.getValue().getStatus())
                .as("Transaction should be recorded with STARTED status on insert")
                .isEqualTo("STARTED");

        // 1b. Capture all updateStatus calls to verify transition sequence
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(sagaTransactionMapper, atLeast(2))
                .updateStatus(eq(sagaId), statusCaptor.capture(), any());

        List<String> recordedStatuses = statusCaptor.getAllValues();

        // 1c. First update should be IN_PROGRESS
        assertThat(recordedStatuses.getFirst())
                .as("First status update should be IN_PROGRESS")
                .isEqualTo("IN_PROGRESS");

        // 1d. Last update should be the expected terminal status
        String expectedTerminal = scenario.expectedOutcome().name();
        assertThat(recordedStatuses.getLast())
                .as("Last status update should be %s", expectedTerminal)
                .isEqualTo(expectedTerminal);

        // 1e. Full transition sequence: STARTED (insert) → IN_PROGRESS → terminal
        List<String> fullTransition = new ArrayList<>();
        fullTransition.add("STARTED");
        fullTransition.addAll(recordedStatuses);
        assertThat(fullTransition)
                .as("Full transition should be STARTED → IN_PROGRESS → %s", expectedTerminal)
                .startsWith("STARTED", "IN_PROGRESS")
                .endsWith(expectedTerminal);

        // ── 2. Verify step-level state transitions ──

        // 2a. Each step should have been inserted via sagaStepLogMapper.insert()
        // Note: the entity is mutated in-place after insert, so we verify call count
        // rather than captured entity status (which would reflect the final mutated state)
        int expectedStepInserts = scenario.expectedOutcome() == OutcomeType.SUCCESS
                ? scenario.totalSteps()
                : scenario.failAtIndex() + 1; // steps up to and including the failing one
        verify(sagaStepLogMapper, times(expectedStepInserts)).insert(any(SagaStepLogEntity.class));

        // 2b. Each step should have status updates recorded via updateStatus
        ArgumentCaptor<Long> stepLogIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> stepStatusCaptor = ArgumentCaptor.forClass(String.class);
        verify(sagaStepLogMapper, atLeast(expectedStepInserts))
                .updateStatus(stepLogIdCaptor.capture(), stepStatusCaptor.capture(),
                        anyInt(), any());

        List<String> allStepStatuses = stepStatusCaptor.getAllValues();

        // 2c. EXECUTING status should appear (each step transitions through EXECUTING)
        assertThat(allStepStatuses)
                .as("Step status updates should include EXECUTING transitions")
                .contains("EXECUTING");

        // 2d. For success scenario, all steps should reach SUCCESS
        if (scenario.expectedOutcome() == OutcomeType.SUCCESS) {
            long successCount = allStepStatuses.stream()
                    .filter("SUCCESS"::equals)
                    .count();
            assertThat(successCount)
                    .as("All %d steps should have SUCCESS status recorded", scenario.totalSteps())
                    .isEqualTo(scenario.totalSteps());
        }

        // 2e. For failure scenarios, FAILED status should be recorded
        if (scenario.expectedOutcome() != OutcomeType.SUCCESS) {
            assertThat(allStepStatuses)
                    .as("Step statuses should include FAILED for the failing step")
                    .contains("FAILED");
        }

        // 2f. For COMPENSATED scenario, COMPENSATED status should be recorded for completed steps
        if (scenario.expectedOutcome() == OutcomeType.COMPENSATED) {
            long compensatedCount = allStepStatuses.stream()
                    .filter("COMPENSATED"::equals)
                    .count();
            assertThat(compensatedCount)
                    .as("All %d completed steps should have COMPENSATED status",
                            scenario.failAtIndex())
                    .isEqualTo(scenario.failAtIndex());
        }

        // 2g. For MANUAL_RECOVERY_REQUIRED, COMPENSATION_FAILED should be recorded
        if (scenario.expectedOutcome() == OutcomeType.MANUAL_RECOVERY_REQUIRED) {
            assertThat(allStepStatuses)
                    .as("Step statuses should include COMPENSATION_FAILED")
                    .contains("COMPENSATION_FAILED");
        }

        // ── 3. Verify the SAGA result matches expected outcome ──
        assertThat(result.getStatus())
                .as("SAGA result status should match expected outcome")
                .isEqualTo(SagaStatus.valueOf(expectedTerminal));
    }

    // ── Helper: Build steps based on scenario ──

    private List<SagaStep> buildSteps(StateRecordingScenario scenario) {
        List<SagaStep> steps = new ArrayList<>();

        for (int i = 0; i < scenario.totalSteps(); i++) {
            String stepName = scenario.stepNames().get(i);
            String targetTenant = i % 2 == 0
                    ? scenario.targetTenant()
                    : scenario.sourceTenant();

            if (scenario.expectedOutcome() == OutcomeType.SUCCESS) {
                // All steps succeed
                steps.add(SagaStep.builder()
                        .stepName(stepName)
                        .targetTenant(targetTenant)
                        .action(params -> Map.of("result", "success"))
                        .compensationAction(params -> Map.of("compensated", "true"))
                        .parameters(Map.of())
                        .build());
            } else if (i == scenario.failAtIndex()) {
                // This step fails (forward action throws)
                steps.add(SagaStep.builder()
                        .stepName(stepName)
                        .targetTenant(targetTenant)
                        .action(params -> {
                            throw new RuntimeException("Step 실패: " + stepName);
                        })
                        .compensationAction(params -> Map.of())
                        .parameters(Map.of())
                        .build());
            } else if (scenario.expectedOutcome() == OutcomeType.MANUAL_RECOVERY_REQUIRED
                    && i == scenario.compensationFailStepIndex()) {
                // This step succeeds forward but compensation always fails
                steps.add(SagaStep.builder()
                        .stepName(stepName)
                        .targetTenant(targetTenant)
                        .action(params -> Map.of("result", "success"))
                        .compensationAction(params -> {
                            throw new RuntimeException("보상 실패: " + stepName);
                        })
                        .parameters(Map.of())
                        .build());
            } else {
                // Normal step: succeeds forward, compensation succeeds
                steps.add(SagaStep.builder()
                        .stepName(stepName)
                        .targetTenant(targetTenant)
                        .action(params -> Map.of("result", "success"))
                        .compensationAction(params -> Map.of("compensated", "true"))
                        .parameters(Map.of())
                        .build());
            }
        }

        return steps;
    }
}
