package com.multitenant.core.crosstenant;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

import com.multitenant.api.model.CrossTenantQueryRequest;
import com.multitenant.api.model.CrossTenantQueryResult;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.saga.SagaManager;

import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Property 13: 크로스테넌트 조회 완전성 (옵션 1)
 * <p>
 * 임의의 업무처리동의가 유효한 계약에 대해, 대상 테넌트에서 크로스테넌트 조회를 실행하면
 * 원본 테넌트의 복제 데이터와 대상 테넌트의 데이터가 모두 포함된 결과가 반환되어야 한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 sourceTenant, targetTenant, contractId, queryType, 복제 데이터, 로컬 데이터를 생성한다
 * - queryReplicated 호출 시 결과에 sourceData(복제 데이터)와 targetData(로컬 데이터)가
 *   모두 포함되는지 검증한다
 * - 결과의 sourceData 건수가 복제 데이터 건수와 동일하고,
 *   targetData 건수가 로컬 데이터 건수와 동일한지 검증한다
 * </p>
 * <b>Validates: Requirements 3.1</b>
 */
@Tag("Feature: multi-tenant-poc, Property 13: 크로스테넌트 조회 완전성 (옵션 1)")
class CrossTenantQueryReplicatedPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tenantIds() {
        return Arbitraries.of("tenantA", "tenantB", "tenantC", "tenantD");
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
    Arbitrary<String> queryTypes() {
        return Arbitraries.of("CONTRACT", "BILLING", "PAYMENT", "ORDER", "DEFAULT");
    }

    /**
     * Generates a list of replicated source data records (from the source tenant,
     * stored in the target tenant's schema via replication).
     */
    @Provide
    Arbitrary<List<Map<String, Object>>> replicatedSourceDataList() {
        Arbitrary<Map<String, Object>> record = Combinators.combine(
                contractIds(),
                Arbitraries.strings().alpha().ofMinLength(2).ofMaxLength(10),
                Arbitraries.integers().between(1000, 99999)
        ).as((contractId, name, amount) -> Map.<String, Object>of(
                "CONTRACT_ID", contractId,
                "NAME", name,
                "AMOUNT", amount,
                "DATA_SOURCE", "REPLICATED"
        ));
        return record.list().ofMinSize(1).ofMaxSize(5);
    }

    /**
     * Generates a list of local target tenant data records.
     */
    @Provide
    Arbitrary<List<Map<String, Object>>> localTargetDataList() {
        Arbitrary<Map<String, Object>> record = Combinators.combine(
                contractIds(),
                Arbitraries.strings().alpha().ofMinLength(2).ofMaxLength(10),
                Arbitraries.integers().between(1000, 99999)
        ).as((contractId, name, amount) -> Map.<String, Object>of(
                "CONTRACT_ID", contractId,
                "NAME", name,
                "AMOUNT", amount,
                "DATA_SOURCE", "LOCAL"
        ));
        return record.list().ofMinSize(1).ofMaxSize(5);
    }

    /**
     * Generates a complete cross-tenant query scenario with source != target.
     */
    @Provide
    Arbitrary<QueryReplicatedScenario> queryScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                queryTypes(),
                replicatedSourceDataList(),
                localTargetDataList()
        ).as((source, target, contractId, queryType, sourceData, targetData) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;
            return new QueryReplicatedScenario(
                    source, finalTarget, contractId, queryType, sourceData, targetData);
        });
    }

    record QueryReplicatedScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            String queryType,
            List<Map<String, Object>> replicatedSourceData,
            List<Map<String, Object>> localTargetData
    ) {}

    // ── Property Tests ──

    /**
     * Property 13: 크로스테넌트 조회 완전성 (옵션 1) - 복제 데이터와 로컬 데이터 모두 포함 검증
     * <p>
     * 임의의 업무처리동의 유효 계약에 대해 queryReplicated()를 호출하면,
     * 결과에 복제 데이터(sourceData)와 대상 테넌트 로컬 데이터(targetData)가
     * 모두 포함되어야 한다.
     * </p>
     * <b>Validates: Requirements 3.1</b>
     */
    @Property(tries = 100)
    void queryReplicatedShouldReturnBothReplicatedAndLocalData(
            @ForAll("queryScenarios") QueryReplicatedScenario scenario
    ) {
        // Setup mocks
        TenantDataSourceManager dsManager = mock(TenantDataSourceManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        SagaManager sagaManager = mock(SagaManager.class);
        SagaTransactionMapper txMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper stepMapper = mock(SagaStepLogMapper.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);
        SqlSession sqlSession = mock(SqlSession.class);

        when(restClientBuilder.build()).thenReturn(restClient);
        when(dsManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(targetFactory.openSession()).thenReturn(sqlSession);

        // Mock replicated source data query
        doReturn(scenario.replicatedSourceData())
                .when(sqlSession).selectList(eq("crossTenant.selectReplicatedData"), any());
        // Mock local target data query
        doReturn(scenario.localTargetData())
                .when(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

        CrossTenantCoordinator coordinator = new CrossTenantCoordinator(
                dsManager, restClientBuilder, sagaManager, txMapper, stepMapper);

        // Build request
        CrossTenantQueryRequest request = CrossTenantQueryRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .queryType(scenario.queryType())
                .build();

        // Execute
        CrossTenantQueryResult result = coordinator.queryReplicated(request);

        // Verify: query succeeded
        assertThat(result.isSuccess())
                .as("queryReplicated should succeed for valid consent contract")
                .isTrue();

        // Verify: sourceData contains all replicated data
        assertThat(result.getSourceData())
                .as("Result sourceData should contain all replicated source data (%d records)",
                        scenario.replicatedSourceData().size())
                .isNotNull()
                .hasSize(scenario.replicatedSourceData().size())
                .containsExactlyElementsOf(scenario.replicatedSourceData());

        // Verify: targetData contains all local data
        assertThat(result.getTargetData())
                .as("Result targetData should contain all local target data (%d records)",
                        scenario.localTargetData().size())
                .isNotNull()
                .hasSize(scenario.localTargetData().size())
                .containsExactlyElementsOf(scenario.localTargetData());

        // Verify: both data sets are non-empty (completeness)
        assertThat(result.getSourceData())
                .as("Replicated source data should not be empty for valid consent")
                .isNotEmpty();
        assertThat(result.getTargetData())
                .as("Local target data should not be empty for valid consent")
                .isNotEmpty();

        // Verify: no error message
        assertThat(result.getErrorMessage())
                .as("No error message should be present on successful query")
                .isNull();
    }

    /**
     * Property 13: 크로스테넌트 조회 완전성 (옵션 1) - 데이터 격리 검증
     * <p>
     * 임의의 업무처리동의 유효 계약에 대해 queryReplicated()를 호출하면,
     * 대상 테넌트의 SqlSessionFactory를 통해 복제 데이터와 로컬 데이터를
     * 각각 별도의 MyBatis 쿼리로 조회하며, 두 결과가 혼합되지 않아야 한다.
     * </p>
     * <b>Validates: Requirements 3.1</b>
     */
    @Property(tries = 100)
    void queryReplicatedShouldQueryTargetTenantFactoryForBothDataSets(
            @ForAll("queryScenarios") QueryReplicatedScenario scenario
    ) {
        // Setup mocks
        TenantDataSourceManager dsManager = mock(TenantDataSourceManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        SagaManager sagaManager = mock(SagaManager.class);
        SagaTransactionMapper txMapper = mock(SagaTransactionMapper.class);
        SagaStepLogMapper stepMapper = mock(SagaStepLogMapper.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);
        SqlSession sqlSession = mock(SqlSession.class);

        when(restClientBuilder.build()).thenReturn(restClient);
        when(dsManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(targetFactory.openSession()).thenReturn(sqlSession);

        doReturn(scenario.replicatedSourceData())
                .when(sqlSession).selectList(eq("crossTenant.selectReplicatedData"), any());
        doReturn(scenario.localTargetData())
                .when(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

        CrossTenantCoordinator coordinator = new CrossTenantCoordinator(
                dsManager, restClientBuilder, sagaManager, txMapper, stepMapper);

        CrossTenantQueryRequest request = CrossTenantQueryRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .queryType(scenario.queryType())
                .build();

        CrossTenantQueryResult result = coordinator.queryReplicated(request);

        // Verify: the target tenant's SqlSessionFactory was used
        verify(dsManager).getSqlSessionFactory(scenario.targetTenant());

        // Verify: both queries were executed via the target tenant's session
        verify(sqlSession).selectList(eq("crossTenant.selectReplicatedData"), any());
        verify(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

        // Verify: sourceData and targetData are distinct (not mixed)
        if (result.isSuccess()) {
            // sourceData should match replicated data exactly
            assertThat(result.getSourceData())
                    .as("sourceData should be exactly the replicated data, not mixed with local data")
                    .isEqualTo(scenario.replicatedSourceData());

            // targetData should match local data exactly
            assertThat(result.getTargetData())
                    .as("targetData should be exactly the local data, not mixed with replicated data")
                    .isEqualTo(scenario.localTargetData());
        }
    }
}
