package com.multitenant.internal.saga;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import net.jqwik.api.*;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.OperatorNotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Property 11: REST API 재시도 정책
 * <p>
 * 임의의 REST API 호출 실패에 대해 재시도 최대 3회, 이후 보상 트랜잭션 실행 검증.
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 Step 수(1~4)와 REST API Step 위치를 생성한다
 * - REST API Step에는 RetryPolicy(maxRetries=3)를 설정하고, 항상 실패하는 액션을 부여한다
 * - REST API Step 이전의 Step들은 성공하며, 각각 보상 액션을 가진다
 * - SAGA 실행 후 REST API Step의 총 호출 횟수가 최대 4회(1회 초기 + 3회 재시도)인지 검증한다
 * - 모든 재시도 실패 후 보상 트랜잭션이 실행되어 COMPENSATED 또는 MANUAL_RECOVERY_REQUIRED 상태인지 검증한다
 * </p>
 * <b>Validates: Requirements 3.9</b>
 */
@Tag("Feature: multi-tenant-poc, Property 11: REST API 재시도 정책")
class SagaManagerRetryPBTTest {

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
                "테넌트스키마변경", "로컬DB변경", "빌링데이터변경",
                "수납처리", "계약정보변경"
        );
    }

    /**
     * REST API 재시도 시나리오를 생성한다.
     * <p>
     * - precedingStepCount: REST API Step 이전에 성공하는 Step 수 (0~3)
     * - REST API Step은 항상 실패하며 RetryPolicy(maxRetries=3)가 적용된다
     * </p>
     */
    @Provide
    Arbitrary<RetryScenario> retryScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                transactionTypes(),
                contractIds(),
                Arbitraries.integers().between(0, 3),
                stepNames().list().ofSize(4)
        ).as((source, target, txType, contractId, precedingStepCount, names) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;

            List<String> uniqueNames = makeUnique(names);

            return new RetryScenario(
                    source, finalTarget, txType, contractId,
                    precedingStepCount, uniqueNames
            );
        });
    }

    record RetryScenario(
            String sourceTenant,
            String targetTenant,
            String transactionType,
            String contractId,
            int precedingStepCount,
            List<String> stepNames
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
     * Property 11: REST API 재시도 정책
     * <p>
     * 임의의 REST API 호출 실패에 대해:
     * 1) 재시도 횟수는 최대 3회 (총 호출 = 1 초기 + 3 재시도 = 4회)
     * 2) 모든 재시도 실패 후 보상 트랜잭션이 실행된다
     * </p>
     * <b>Validates: Requirements 3.9</b>
     */
    @Property(tries = 100)
    void restApiRetryShouldNotExceedThreeAndCompensateOnAllFailures(
            @ForAll("retryScenarios") RetryScenario scenario
    ) {
        // Mock dependencies
        SagaTransactionMapper sagaTransactionMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper sagaStepLogMapper = mock(SagaStepLogMapper.class);
        OperatorNotificationService notificationService = mock(OperatorNotificationService.class);
        SagaManagerImpl sagaManager = new SagaManagerImpl(
                sagaTransactionMapper, sagaStepLogMapper, notificationService);

        // Track REST API call count
        AtomicInteger apiCallCount = new AtomicInteger(0);
        // Track compensation calls for preceding steps
        List<AtomicInteger> compensationCounts = new ArrayList<>();

        // Build steps: preceding successful steps + 1 always-failing REST API step
        List<SagaStep> steps = new ArrayList<>();

        for (int i = 0; i < scenario.precedingStepCount(); i++) {
            AtomicInteger compCount = new AtomicInteger(0);
            compensationCounts.add(compCount);

            steps.add(SagaStep.builder()
                    .stepName(scenario.stepNames().get(i))
                    .targetTenant(i % 2 == 0 ? scenario.targetTenant() : scenario.sourceTenant())
                    .action(params -> Map.of("result", "success"))
                    .compensationAction(params -> {
                        compCount.incrementAndGet();
                        return Map.of("compensated", "true");
                    })
                    .parameters(Map.of())
                    .build());
        }

        // REST API step: always fails, with RetryPolicy maxRetries=3
        String restApiStepName = "REST-API-" + scenario.stepNames().get(scenario.precedingStepCount());
        steps.add(SagaStep.builder()
                .stepName(restApiStepName)
                .targetTenant(scenario.sourceTenant())
                .action(params -> {
                    apiCallCount.incrementAndGet();
                    throw new RuntimeException("REST API 호출 실패");
                })
                .compensationAction(params -> Map.of())
                .retryPolicy(RetryPolicy.builder()
                        .maxRetries(3)
                        .retryDelayMillis(0)  // no delay for test speed
                        .retryEnabled(true)
                        .build())
                .parameters(Map.of())
                .build());

        SagaDefinition definition = SagaDefinition.builder()
                .sagaId("saga-retry-pbt-" + System.nanoTime())
                .transactionType(scenario.transactionType())
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .steps(steps)
                .build();

        // Execute SAGA
        SagaResult result = sagaManager.execute(definition);

        // 1. REST API call count should be exactly 4 (1 initial + 3 retries)
        assertThat(apiCallCount.get())
                .as("REST API should be called exactly 4 times (1 initial + 3 retries)")
                .isEqualTo(4);

        // 2. Total retry count should not exceed maxRetries (3)
        assertThat(apiCallCount.get() - 1)
                .as("Retry count should not exceed maxRetries=3")
                .isLessThanOrEqualTo(3);

        // 3. After all retries fail, compensation should be triggered
        assertThat(result.getStatus())
                .as("After all retries fail, SAGA should be COMPENSATED or MANUAL_RECOVERY_REQUIRED")
                .isIn(SagaStatus.COMPENSATED, SagaStatus.MANUAL_RECOVERY_REQUIRED);

        // 4. If there were preceding steps, they should have been compensated
        if (scenario.precedingStepCount() > 0) {
            // Each preceding step's compensation should have been called exactly once
            for (int i = 0; i < compensationCounts.size(); i++) {
                assertThat(compensationCounts.get(i).get())
                        .as("Preceding step %d compensation should be called exactly once", i)
                        .isEqualTo(1);
            }

            // Result should be COMPENSATED (since compensation actions succeed)
            assertThat(result.getStatus())
                    .as("With successful compensations, status should be COMPENSATED")
                    .isEqualTo(SagaStatus.COMPENSATED);
        }

        // 5. The REST API step should have FAILED status in step results
        assertThat(result.getStepResults())
                .as("Step results should contain the failed REST API step")
                .anyMatch(sr -> sr.getStepName().equals(restApiStepName)
                        && "FAILED".equals(sr.getStatus()));

        // 6. Error message should reference the REST API failure
        assertThat(result.getErrorMessage())
                .as("Error message should contain REST API failure info")
                .contains("REST API 호출 실패");
    }
}
