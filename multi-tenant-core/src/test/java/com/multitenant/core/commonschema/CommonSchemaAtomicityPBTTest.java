package com.multitenant.core.commonschema;

import java.util.HashMap;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.web.client.RestClient;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.saga.SagaManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 15: 공통 스키마 단일 트랜잭션 원자성
 * <p>
 * 임의의 공통 스키마만 변경하는 작업(수납 처리 등)에서 오류가 발생하면,
 * 공통 스키마의 모든 변경이 롤백되어야 한다 (부분 반영 없음).
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 CommonSchemaRequest를 생성하여 processSingleTransaction 호출
 * - SqlSession.update()에서 예외를 발생시킴
 * - SqlSession이 try-with-resources로 닫히면서 commit()이 호출되지 않음을 검증
 * - 결과가 success=false이고 errorMessage가 포함됨을 검증
 * </p>
 * <b>Validates: Requirements 4.2, 4.6, 4.8</b>
 */
@Tag("Feature: multi-tenant-poc, Property 15: 공통 스키마 단일 트랜잭션 원자성")
class CommonSchemaAtomicityPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tenantIds() {
        return Arbitraries.of("tenantA", "tenantB", "tenantC", "tenantD", "tenantE");
    }

    @Provide
    Arbitrary<String> contractIds() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(10)
                .map(s -> "C" + s.toUpperCase());
    }

    @Provide
    Arbitrary<String> operationTypes() {
        return Arbitraries.of("PAYMENT", "BILLING", "RECEIPT", "ADJUSTMENT", "REFUND");
    }

    @Provide
    Arbitrary<Map<String, Object>> parameterMaps() {
        return Combinators.combine(
                Arbitraries.integers().between(100, 1000000),
                Arbitraries.of("CARD", "CASH", "TRANSFER", "AUTO"),
                Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(20)
        ).as((amount, method, note) -> {
            Map<String, Object> params = new HashMap<>();
            params.put("amount", amount);
            params.put("paymentMethod", method);
            params.put("note", note);
            return params;
        });
    }

    @Provide
    Arbitrary<RuntimeException> dbExceptions() {
        return Arbitraries.of(
                new RuntimeException("DB connection lost"),
                new RuntimeException("Constraint violation"),
                new RuntimeException("Deadlock detected"),
                new RuntimeException("Timeout expired"),
                new RuntimeException("Unique key violation")
        );
    }

    /**
     * Generates a complete atomicity test scenario with a valid CommonSchemaRequest
     * and an exception to simulate during SqlSession.update().
     */
    @Provide
    Arbitrary<AtomicityScenario> atomicityScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                operationTypes(),
                parameterMaps(),
                dbExceptions()
        ).as((source, target, contractId, opType, params, exception) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;
            CommonSchemaRequest request = CommonSchemaRequest.builder()
                    .sourceTenant(source)
                    .targetTenant(finalTarget)
                    .contractId(contractId)
                    .operationType(opType)
                    .parameters(params)
                    .build();
            return new AtomicityScenario(request, exception);
        });
    }

    record AtomicityScenario(
            CommonSchemaRequest request,
            RuntimeException simulatedException
    ) {}

    // ── Property Test ──

    /**
     * Property 15: 공통 스키마 단일 트랜잭션 원자성
     * <p>
     * 임의의 공통 스키마만 변경하는 작업에서 오류 발생 시:
     * 1. commit()이 호출되지 않아야 한다 (변경이 반영되지 않음)
     * 2. 결과의 success가 false여야 한다
     * 3. 결과의 errorMessage에 오류 정보가 포함되어야 한다
     * 4. 결과의 recordCount가 0이어야 한다
     * 5. SqlSession이 정상적으로 닫혀야 한다 (try-with-resources)
     * </p>
     * <b>Validates: Requirements 4.2, 4.6, 4.8</b>
     */
    @Property(tries = 100)
    void errorDuringCommonSchemaChangeShouldRollbackAllChanges(
            @ForAll("atomicityScenarios") AtomicityScenario scenario
    ) {
        // Setup mocks
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        SagaManager sagaManager = mock(SagaManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        when(restClientBuilder.build()).thenReturn(restClient);

        SqlSessionFactory sqlSessionFactory = mock(SqlSessionFactory.class);
        SqlSession sqlSession = mock(SqlSession.class);

        when(dataSourceManager.getSqlSessionFactory(scenario.request().getSourceTenant()))
                .thenReturn(sqlSessionFactory);
        when(sqlSessionFactory.openSession()).thenReturn(sqlSession);

        // Configure update to throw exception (simulating error during common schema change)
        String expectedStatement = "commonSchema." + scenario.request().getOperationType();
        when(sqlSession.update(eq(expectedStatement), any(Map.class)))
                .thenThrow(scenario.simulatedException());

        CommonSchemaProcessor processor = new CommonSchemaProcessor(
                dataSourceManager, sagaManager, restClientBuilder);

        // Execute
        CommonSchemaResult result = processor.processSingleTransaction(scenario.request());

        // 1. commit() must NOT have been called (no partial changes applied)
        verify(sqlSession, never()).commit();

        // 2. Result must indicate failure
        assertThat(result.isSuccess())
                .as("Result should be failure when exception occurs during common schema change")
                .isFalse();

        // 3. Error message must contain the exception information
        assertThat(result.getErrorMessage())
                .as("Error message should contain the exception details")
                .isNotNull()
                .isNotBlank()
                .contains(scenario.simulatedException().getMessage());

        // 4. Record count must be 0 (no records should be reported as changed)
        assertThat(result.getRecordCount())
                .as("Record count should be 0 when transaction fails")
                .isEqualTo(0);

        // 5. SqlSession must be closed (try-with-resources ensures this)
        verify(sqlSession).close();
    }

    /**
     * Property 15 (보완): 정상 처리 시 commit이 호출되고 성공 결과가 반환됨을 검증.
     * 이를 통해 오류 시에만 롤백이 발생하고, 정상 시에는 커밋됨을 대조 확인한다.
     * <b>Validates: Requirements 4.2, 4.6, 4.8</b>
     */
    @Property(tries = 100)
    void successfulCommonSchemaChangeShouldCommit(
            @ForAll("atomicityScenarios") AtomicityScenario scenario
    ) {
        // Setup mocks
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        SagaManager sagaManager = mock(SagaManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        when(restClientBuilder.build()).thenReturn(restClient);

        SqlSessionFactory sqlSessionFactory = mock(SqlSessionFactory.class);
        SqlSession sqlSession = mock(SqlSession.class);

        when(dataSourceManager.getSqlSessionFactory(scenario.request().getSourceTenant()))
                .thenReturn(sqlSessionFactory);
        when(sqlSessionFactory.openSession()).thenReturn(sqlSession);

        // Configure update to succeed
        int affectedRows = Arbitraries.integers().between(1, 100).sample();
        String expectedStatement = "commonSchema." + scenario.request().getOperationType();
        when(sqlSession.update(eq(expectedStatement), any(Map.class)))
                .thenReturn(affectedRows);

        CommonSchemaProcessor processor = new CommonSchemaProcessor(
                dataSourceManager, sagaManager, restClientBuilder);

        // Execute
        CommonSchemaResult result = processor.processSingleTransaction(scenario.request());

        // 1. commit() MUST have been called (changes applied)
        verify(sqlSession).commit();

        // 2. Result must indicate success
        assertThat(result.isSuccess())
                .as("Result should be success when no exception occurs")
                .isTrue();

        // 3. No error message
        assertThat(result.getErrorMessage())
                .as("Error message should be null on success")
                .isNull();

        // 4. Record count should match affected rows
        assertThat(result.getRecordCount())
                .as("Record count should match the number of affected rows")
                .isEqualTo(affectedRows);

        // 5. SqlSession must be closed
        verify(sqlSession).close();
    }
}
