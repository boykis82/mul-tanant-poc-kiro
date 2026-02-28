package com.multitenant.internal.saga;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.jqwik.api.*;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.OperatorNotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 10: SAGA 보상 트랜잭션 복원
 * <p>
 * 임의의 SAGA 트랜잭션에서 Step 실패 시 보상 후 모든 스키마 데이터가
 * 시작 전 상태와 동일한지 검증한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 각 Step의 정방향 액션은 스키마 상태(Map)에 데이터를 변경(추가)한다
 * - 각 Step의 보상 액션은 정방향 액션의 변경을 되돌린다
 * - failAtIndex번째 Step에서 예외를 발생시킨다
 * - 보상 트랜잭션 실행 후 스키마 상태가 초기 상태와 동일한지 검증한다
 * </p>
 * <b>Validates: Requirements 3.4, 4.4</b>
 */
@Tag("Feature: multi-tenant-poc, Property 10: SAGA 보상 트랜잭션 복원")
class SagaManagerCompensationPBTTest {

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

    @Provide
    Arbitrary<String> schemaKeys() {
        return Arbitraries.of(
                "billing_amount", "contract_status", "payment_record",
                "tenant_data", "common_data", "order_info",
                "party_info", "invoice_data", "receipt_data"
        );
    }

    @Provide
    Arbitrary<String> schemaValues() {
        return Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(20);
    }


    /**
     * Generates a compensation scenario with:
     * - totalSteps: total number of steps (2~5)
     * - failAtIndex: which step fails (1 to totalSteps-1, so at least 1 succeeds)
     * - Each step modifies a unique schema key, and its compensation reverts it
     */
    @Provide
    Arbitrary<CompensationScenario> compensationScenarios() {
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
                    schemaKeys().list().ofSize(totalSteps),
                    schemaValues().list().ofSize(totalSteps),
                    Arbitraries.integers().between(1, totalSteps - 1)
            ).as((names, keys, values, failIdx) -> {
                // Ensure unique step names and schema keys
                List<String> uniqueNames = makeUnique(names);
                List<String> uniqueKeys = makeUnique(keys);

                List<StepSpec> stepSpecs = new ArrayList<>();
                for (int i = 0; i < totalSteps; i++) {
                    stepSpecs.add(new StepSpec(
                            uniqueNames.get(i),
                            i % 2 == 0 ? source : finalTarget,
                            uniqueKeys.get(i),
                            values.get(i)
                    ));
                }

                return new CompensationScenario(
                        source, finalTarget, txType, contractId,
                        stepSpecs, failIdx
                );
            });
        });
    }

    record StepSpec(String stepName, String targetTenant, String schemaKey, String newValue) {}

    record CompensationScenario(
            String sourceTenant,
            String targetTenant,
            String transactionType,
            String contractId,
            List<StepSpec> stepSpecs,
            int failAtIndex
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
     * Property 10: SAGA 보상 트랜잭션 복원
     * <p>
     * 임의의 SAGA 트랜잭션에서 Step 실패 시 보상 트랜잭션 실행 후
     * 모든 스키마 데이터가 트랜잭션 시작 전 상태와 동일해야 한다.
     * </p>
     * <p>
     * 각 Step의 정방향 액션은 공유 스키마 상태(Map)에 key-value를 추가하고,
     * 보상 액션은 해당 key를 제거하여 원래 상태로 복원한다.
     * failAtIndex번째 Step에서 예외를 발생시켜 보상 흐름을 트리거한다.
     * 보상 완료 후 스키마 상태가 초기 상태(빈 Map)와 동일한지 검증한다.
     * </p>
     * <b>Validates: Requirements 3.4, 4.4</b>
     */
    @Property(tries = 100)
    void sagaCompensationShouldRestoreSchemaDataToPreTransactionState(
            @ForAll("compensationScenarios") CompensationScenario scenario
    ) {
        // Mock dependencies
        SagaTransactionMapper sagaTransactionMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper sagaStepLogMapper = mock(SagaStepLogMapper.class);
        OperatorNotificationService notificationService = mock(OperatorNotificationService.class);
        SagaManagerImpl sagaManager = new SagaManagerImpl(
                sagaTransactionMapper, sagaStepLogMapper, notificationService);

        // Shared mutable schema state simulating DB data across schemas
        Map<String, String> schemaState = new ConcurrentHashMap<>();

        // Capture the initial state (empty - no data before transaction)
        Map<String, String> initialState = new HashMap<>(schemaState);

        // Build SagaSteps
        List<SagaStep> steps = new ArrayList<>();
        for (int i = 0; i < scenario.stepSpecs().size(); i++) {
            StepSpec spec = scenario.stepSpecs().get(i);

            if (i == scenario.failAtIndex()) {
                // This step's forward action throws an exception
                steps.add(SagaStep.builder()
                        .stepName(spec.stepName())
                        .targetTenant(spec.targetTenant())
                        .action(params -> {
                            throw new RuntimeException("Simulated failure at " + spec.stepName());
                        })
                        .compensationAction(params -> {
                            // Should not be called for the failing step
                            return Map.of();
                        })
                        .parameters(Map.of("key", spec.schemaKey(), "value", spec.newValue()))
                        .build());
            } else {
                // Forward action: add data to schema state
                final String key = spec.schemaKey();
                final String value = spec.newValue();
                steps.add(SagaStep.builder()
                        .stepName(spec.stepName())
                        .targetTenant(spec.targetTenant())
                        .action(params -> {
                            schemaState.put(key, value);
                            return Map.of("modified_key", key);
                        })
                        .compensationAction(params -> {
                            schemaState.remove(key);
                            return Map.of("restored_key", key);
                        })
                        .parameters(Map.of("key", key, "value", value))
                        .build());
            }
        }

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-pbt-" + System.nanoTime())
                .transactionType(scenario.transactionType())
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .steps(steps)
                .build();

        // Execute SAGA (will fail at failAtIndex and trigger compensation)
        SagaResult result = sagaManager.execute(definition);

        // 1. SAGA should be COMPENSATED (not SUCCESS)
        assertThat(result.getStatus())
                .as("SAGA should be COMPENSATED after step failure at index %d",
                        scenario.failAtIndex())
                .isEqualTo(SagaStatus.COMPENSATED);

        // 2. Schema state should be restored to initial state (pre-transaction)
        assertThat(schemaState)
                .as("Schema data should be identical to pre-transaction state after compensation. " +
                    "Steps completed before failure: %d, failAtIndex: %d",
                    scenario.failAtIndex(), scenario.failAtIndex())
                .isEqualTo(initialState);

        // 3. All completed steps before failure should have COMPENSATED status
        List<String> compensatedStepNames = result.getStepResults().stream()
                .filter(sr -> "COMPENSATED".equals(sr.getStatus()))
                .map(sr -> sr.getStepName())
                .toList();
        assertThat(compensatedStepNames)
                .as("All %d completed steps should be compensated", scenario.failAtIndex())
                .hasSize(scenario.failAtIndex());

        // 4. The failing step should have FAILED status
        assertThat(result.getStepResults().get(scenario.failAtIndex()).getStatus())
                .as("The failing step at index %d should have FAILED status", scenario.failAtIndex())
                .isEqualTo("FAILED");

        // 5. Error message should reference the failing step
        assertThat(result.getErrorMessage())
                .as("Error message should contain the failing step name")
                .contains(scenario.stepSpecs().get(scenario.failAtIndex()).stepName());
    }
}
