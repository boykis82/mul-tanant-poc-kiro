package com.multitenant.core.crosstenant;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.jqwik.api.*;

import com.multitenant.api.model.CrossTenantTransactionRequest;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.TenantOperation;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.saga.SagaDefinition;
import com.multitenant.internal.saga.SagaManager;
import com.multitenant.internal.saga.SagaStep;

import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Property 9: 원본 테넌트 변경 원칙
 * <p>
 * 임의의 크로스테넌트 변경 요청에 대해 (옵션 1, 옵션 2 모두),
 * 원본 테넌트의 데이터 변경은 항상 원본 테넌트 스키마에 반영되어야 한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 sourceTenant, targetTenant, operationType, operations를 생성한다
 * - buildSagaDefinition으로 SAGA 정의를 구성한다
 * - 원본 테넌트 대상 오퍼레이션이 항상 원본 테넌트 스키마(targetTenant == sourceTenant)에
 *   할당되는지 검증한다
 * - executeTransaction 실행 시 원본 테넌트 변경이 원본 테넌트 스키마에만 기록되는지 검증한다
 * </p>
 * <b>Validates: Requirements 3.2, 3.7</b>
 */
@Tag("Feature: multi-tenant-poc, Property 9: 원본 테넌트 변경 원칙")
class CrossTenantSourceTenantPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tenantIds() {
        return Arbitraries.of("tenantA", "tenantB", "tenantC", "tenantD");
    }

    @Provide
    Arbitrary<String> operationTypes() {
        return Arbitraries.of("REPLICATION", "REST_API");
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
    Arbitrary<String> operationNames() {
        return Arbitraries.of(
                "updateBilling", "updateContract", "updatePayment",
                "updateParty", "updateOrder", "updateInvoice",
                "updateReceipt", "updateSubscription", "updateAccount"
        );
    }


    /**
     * Generates a cross-tenant transaction scenario with mixed source and target operations.
     * Ensures sourceTenant != targetTenant and at least one source tenant operation exists.
     */
    @Provide
    Arbitrary<CrossTenantScenario> crossTenantScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                operationTypes(),
                contractIds(),
                Arbitraries.integers().between(1, 3),  // number of source ops
                Arbitraries.integers().between(0, 3)   // number of target ops
        ).flatAs((source, target, opType, contractId, sourceOpCount, targetOpCount) -> {
            // Ensure source != target
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;

            return Combinators.combine(
                    operationNames().list().ofSize(sourceOpCount + targetOpCount),
                    Arbitraries.integers().between(100, 9999).list().ofSize(sourceOpCount + targetOpCount)
            ).as((names, amounts) -> {
                List<String> uniqueNames = makeUnique(names);
                List<TenantOperation> operations = new ArrayList<>();

                // Source tenant operations (should go to source schema)
                for (int i = 0; i < sourceOpCount; i++) {
                    operations.add(TenantOperation.builder()
                            .targetTenant(source)
                            .operationName(uniqueNames.get(i))
                            .parameters(Map.of("amount", amounts.get(i)))
                            .compensationOperation(TenantOperation.builder()
                                    .operationName("rollback_" + uniqueNames.get(i))
                                    .parameters(Map.of("amount", amounts.get(i)))
                                    .build())
                            .build());
                }

                // Target tenant operations (should go to target schema)
                for (int i = 0; i < targetOpCount; i++) {
                    int idx = sourceOpCount + i;
                    operations.add(TenantOperation.builder()
                            .targetTenant(finalTarget)
                            .operationName(uniqueNames.get(idx))
                            .parameters(Map.of("amount", amounts.get(idx)))
                            .compensationOperation(TenantOperation.builder()
                                    .operationName("rollback_" + uniqueNames.get(idx))
                                    .parameters(Map.of("amount", amounts.get(idx)))
                                    .build())
                            .build());
                }

                return new CrossTenantScenario(source, finalTarget, opType, contractId,
                        operations, sourceOpCount, targetOpCount);
            });
        });
    }

    record CrossTenantScenario(
            String sourceTenant,
            String targetTenant,
            String operationType,
            String contractId,
            List<TenantOperation> operations,
            int sourceOpCount,
            int targetOpCount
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

    // ── Property Tests ──

    /**
     * Property 9: 원본 테넌트 변경 원칙 - SAGA 정의 검증
     * <p>
     * 임의의 크로스테넌트 변경 요청에 대해 buildSagaDefinition이 생성하는
     * SagaDefinition에서 원본 테넌트 대상 오퍼레이션의 Step.targetTenant가
     * 항상 sourceTenant와 동일한지 검증한다.
     * </p>
     * <b>Validates: Requirements 3.2, 3.7</b>
     */
    @Property(tries = 100)
    void sourceTenantChangesShouldAlwaysTargetSourceSchema(
            @ForAll("crossTenantScenarios") CrossTenantScenario scenario
    ) {
        // Setup coordinator with mocks
        TenantDataSourceManager dsManager = mock(TenantDataSourceManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        SagaManager sagaManager = mock(SagaManager.class);
        SagaTransactionMapper txMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper stepMapper = mock(SagaStepLogMapper.class);

        when(restClientBuilder.build()).thenReturn(restClient);

        CrossTenantCoordinator coordinator = new CrossTenantCoordinator(
                dsManager, restClientBuilder, sagaManager, txMapper, stepMapper);

        // Build request
        CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .operationType(scenario.operationType())
                .operations(scenario.operations())
                .build();

        // Build SAGA definition
        SagaDefinition definition = coordinator.buildSagaDefinition(request);

        // Verify: total steps = sourceOpCount + targetOpCount
        assertThat(definition.getSteps())
                .as("Total steps should equal source ops (%d) + target ops (%d)",
                        scenario.sourceOpCount(), scenario.targetOpCount())
                .hasSize(scenario.sourceOpCount() + scenario.targetOpCount());

        // Collect steps that are for source tenant changes
        List<SagaStep> sourceSteps = definition.getSteps().stream()
                .filter(step -> step.getStepName().contains("원본테넌트변경"))
                .toList();

        // 1. Source tenant operations must be assigned to source tenant schema
        assertThat(sourceSteps)
                .as("Number of source tenant steps should match source op count (%d)",
                        scenario.sourceOpCount())
                .hasSize(scenario.sourceOpCount());

        for (SagaStep step : sourceSteps) {
            assertThat(step.getTargetTenant())
                    .as("Source tenant change step '%s' must target source tenant schema '%s', not '%s'",
                            step.getStepName(), scenario.sourceTenant(), scenario.targetTenant())
                    .isEqualTo(scenario.sourceTenant());
        }

        // 2. Target tenant operations must NOT be assigned to source tenant schema
        List<SagaStep> targetSteps = definition.getSteps().stream()
                .filter(step -> step.getStepName().contains("대상테넌트변경"))
                .toList();

        assertThat(targetSteps)
                .as("Number of target tenant steps should match target op count (%d)",
                        scenario.targetOpCount())
                .hasSize(scenario.targetOpCount());

        for (SagaStep step : targetSteps) {
            assertThat(step.getTargetTenant())
                    .as("Target tenant change step '%s' must target target tenant schema '%s'",
                            step.getStepName(), scenario.targetTenant())
                    .isEqualTo(scenario.targetTenant());
        }

        // 3. For REST_API option, source tenant steps must have retryPolicy
        if ("REST_API".equals(scenario.operationType())) {
            for (SagaStep step : sourceSteps) {
                assertThat(step.getRetryPolicy())
                        .as("REST_API source step '%s' must have retryPolicy", step.getStepName())
                        .isNotNull();
            }
        }

        // 4. Target tenant steps should always be local DB (no retryPolicy)
        for (SagaStep step : targetSteps) {
            assertThat(step.getRetryPolicy())
                    .as("Target tenant step '%s' should always use local DB (no retryPolicy)",
                            step.getStepName())
                    .isNull();
        }

        // 5. Target tenant steps should come before source tenant steps (ordering)
        if (!targetSteps.isEmpty() && !sourceSteps.isEmpty()) {
            int lastTargetIdx = -1;
            int firstSourceIdx = Integer.MAX_VALUE;
            for (int i = 0; i < definition.getSteps().size(); i++) {
                SagaStep step = definition.getSteps().get(i);
                if (step.getStepName().contains("대상테넌트변경")) {
                    lastTargetIdx = i;
                }
                if (step.getStepName().contains("원본테넌트변경")) {
                    firstSourceIdx = Math.min(firstSourceIdx, i);
                }
            }
            assertThat(lastTargetIdx)
                    .as("All target tenant steps should come before source tenant steps")
                    .isLessThan(firstSourceIdx);
        }
    }

    /**
     * Property 9: 원본 테넌트 변경 원칙 - 실행 시 스키마 격리 검증
     * <p>
     * 임의의 크로스테넌트 변경 요청을 실행할 때, 원본 테넌트 변경이
     * 원본 테넌트 스키마에만 기록되고 대상 테넌트 스키마에는 기록되지 않는지 검증한다.
     * SagaManager에 전달되는 SagaDefinition의 Step 액션을 캡처하여
     * 각 액션이 올바른 테넌트 스키마에서 실행되는지 확인한다.
     * </p>
     * <b>Validates: Requirements 3.2, 3.7</b>
     */
    @Property(tries = 100)
    void executedSourceTenantChangesShouldOnlyAffectSourceSchema(
            @ForAll("crossTenantScenarios") CrossTenantScenario scenario
    ) {
        // Track which tenant schemas are modified by each step
        Map<String, List<String>> schemaModifications = new ConcurrentHashMap<>();
        schemaModifications.put(scenario.sourceTenant(), new ArrayList<>());
        schemaModifications.put(scenario.targetTenant(), new ArrayList<>());

        // Setup mocks
        TenantDataSourceManager dsManager = mock(TenantDataSourceManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        SagaManager sagaManager = mock(SagaManager.class);
        SagaTransactionMapper txMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper stepMapper = mock(SagaStepLogMapper.class);

        when(restClientBuilder.build()).thenReturn(restClient);

        // Capture the SagaDefinition passed to sagaManager.execute
        when(sagaManager.execute(any(SagaDefinition.class))).thenAnswer(invocation -> {
            SagaDefinition def = invocation.getArgument(0);

            // Inspect each step's targetTenant and record which schema it modifies
            for (SagaStep step : def.getSteps()) {
                String targetSchema = step.getTargetTenant();
                String stepName = step.getStepName();
                schemaModifications.computeIfAbsent(targetSchema, k -> new ArrayList<>())
                        .add(stepName);
            }

            return SagaResult.builder()
                    .sagaId(def.getSagaId())
                    .status(SagaStatus.SUCCESS)
                    .stepResults(List.of())
                    .build();
        });

        CrossTenantCoordinator coordinator = new CrossTenantCoordinator(
                dsManager, restClientBuilder, sagaManager, txMapper, stepMapper);

        // Build and execute request
        CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .operationType(scenario.operationType())
                .operations(scenario.operations())
                .build();

        SagaResult result = coordinator.executeTransaction(request);

        // Verify execution succeeded
        assertThat(result.getStatus()).isEqualTo(SagaStatus.SUCCESS);

        // Verify: source tenant changes are recorded in source schema
        List<String> sourceSchemaOps = schemaModifications.getOrDefault(
                scenario.sourceTenant(), List.of());
        List<String> targetSchemaOps = schemaModifications.getOrDefault(
                scenario.targetTenant(), List.of());

        // All source tenant change steps should be in source schema
        for (String op : sourceSchemaOps) {
            if (op.contains("원본테넌트변경")) {
                // This is correct - source change in source schema
                assertThat(op).contains("원본테넌트변경");
            }
        }

        // No source tenant change steps should be in target schema
        for (String op : targetSchemaOps) {
            assertThat(op)
                    .as("Target schema should not contain source tenant changes, but found: %s", op)
                    .doesNotContain("원본테넌트변경");
        }

        // Source schema should contain exactly sourceOpCount source change operations
        long sourceChangeCount = sourceSchemaOps.stream()
                .filter(op -> op.contains("원본테넌트변경"))
                .count();
        assertThat(sourceChangeCount)
                .as("Source schema should contain exactly %d source tenant change operations",
                        scenario.sourceOpCount())
                .isEqualTo(scenario.sourceOpCount());
    }
}
