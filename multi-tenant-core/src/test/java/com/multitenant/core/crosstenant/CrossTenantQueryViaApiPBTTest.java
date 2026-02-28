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
 * Property 14: 크로스테넌트 조회 완전성 (옵션 2)
 * <p>
 * 임의의 업무처리동의가 유효한 계약에 대해, REST API를 통한 크로스테넌트 조회 결과는
 * 원본 테넌트의 실제 데이터와 동일해야 한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 sourceTenant, targetTenant, contractId, queryType, 원본 데이터를 생성한다
 * - REST API 응답으로 원본 데이터를 반환하도록 모킹한다
 * - queryViaApi 호출 시 결과의 sourceData가 REST API가 반환한 원본 데이터와 동일한지 검증한다
 * </p>
 * <b>Validates: Requirements 3.6</b>
 */
@Tag("Feature: multi-tenant-poc, Property 14: 크로스테넌트 조회 완전성 (옵션 2)")
class CrossTenantQueryViaApiPBTTest {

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
     * Generates a list of source tenant data records (actual data from the source tenant,
     * returned via REST API).
     */
    @Provide
    Arbitrary<List<Map<String, Object>>> sourceDataList() {
        Arbitrary<Map<String, Object>> record = Combinators.combine(
                contractIds(),
                Arbitraries.strings().alpha().ofMinLength(2).ofMaxLength(10),
                Arbitraries.integers().between(1000, 99999)
        ).as((contractId, name, amount) -> Map.<String, Object>of(
                "CONTRACT_ID", contractId,
                "NAME", name,
                "AMOUNT", amount,
                "DATA_SOURCE", "SOURCE_TENANT"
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
     * Generates a complete cross-tenant query via API scenario with source != target.
     */
    @Provide
    Arbitrary<QueryViaApiScenario> queryScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                queryTypes(),
                sourceDataList(),
                localTargetDataList()
        ).as((source, target, contractId, queryType, sourceData, targetData) -> {
            String finalTarget = source.equals(target)
                    ? (source.equals("tenantA") ? "tenantB" : "tenantA")
                    : target;
            return new QueryViaApiScenario(
                    source, finalTarget, contractId, queryType, sourceData, targetData);
        });
    }

    record QueryViaApiScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            String queryType,
            List<Map<String, Object>> apiSourceData,
            List<Map<String, Object>> localTargetData
    ) {}

    // ── Property Tests ──

    /**
     * Property 14: 크로스테넌트 조회 완전성 (옵션 2) - REST API 조회 결과가 원본 데이터와 동일
     * <p>
     * 임의의 업무처리동의 유효 계약에 대해 queryViaApi()를 호출하면,
     * 결과의 sourceData가 REST API가 반환한 원본 테넌트 데이터와 정확히 동일해야 한다.
     * </p>
     * <b>Validates: Requirements 3.6</b>
     */
    @Property(tries = 100)
    @SuppressWarnings("unchecked")
    void queryViaApiShouldReturnDataIdenticalToSourceTenantActualData(
            @ForAll("queryScenarios") QueryViaApiScenario scenario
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

        // Mock REST API call to return source tenant data
        RestClient.RequestHeadersUriSpec<?> getSpec =
                (RestClient.RequestHeadersUriSpec<?>) mock(RestClient.RequestHeadersUriSpec.class);
        RestClient.RequestHeadersSpec<?> headersSpec =
                (RestClient.RequestHeadersSpec<?>) mock(RestClient.RequestHeadersSpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);

        when(restClient.get()).thenReturn((RestClient.RequestHeadersUriSpec) getSpec);
        when(getSpec.uri(any(String.class))).thenReturn((RestClient.RequestHeadersSpec) headersSpec);
        when(headersSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(eq(List.class))).thenReturn((List) scenario.apiSourceData());

        // Mock target tenant SqlSessionFactory for local data query
        when(dsManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(targetFactory.openSession()).thenReturn(sqlSession);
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
        CrossTenantQueryResult result = coordinator.queryViaApi(request);

        // Verify: query succeeded
        assertThat(result.isSuccess())
                .as("queryViaApi should succeed for valid consent contract")
                .isTrue();

        // Verify: sourceData is identical to the actual source tenant data from REST API
        assertThat(result.getSourceData())
                .as("Result sourceData should be identical to source tenant actual data (%d records)",
                        scenario.apiSourceData().size())
                .isNotNull()
                .hasSize(scenario.apiSourceData().size())
                .containsExactlyElementsOf(scenario.apiSourceData());

        // Verify: no error message
        assertThat(result.getErrorMessage())
                .as("No error message should be present on successful query")
                .isNull();
    }

    /**
     * Property 14: 크로스테넌트 조회 완전성 (옵션 2) - REST API를 통해 원본 테넌트 데이터 조회 검증
     * <p>
     * 임의의 업무처리동의 유효 계약에 대해 queryViaApi()를 호출하면,
     * REST API를 통해 원본 테넌트의 데이터를 조회하고, 대상 테넌트의 로컬 데이터도
     * 함께 반환하며, 두 데이터가 혼합되지 않아야 한다.
     * </p>
     * <b>Validates: Requirements 3.6</b>
     */
    @Property(tries = 100)
    @SuppressWarnings("unchecked")
    void queryViaApiShouldUseRestApiForSourceAndLocalDbForTarget(
            @ForAll("queryScenarios") QueryViaApiScenario scenario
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

        // Mock REST API call
        RestClient.RequestHeadersUriSpec<?> getSpec =
                (RestClient.RequestHeadersUriSpec<?>) mock(RestClient.RequestHeadersUriSpec.class);
        RestClient.RequestHeadersSpec<?> headersSpec =
                (RestClient.RequestHeadersSpec<?>) mock(RestClient.RequestHeadersSpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);

        when(restClient.get()).thenReturn((RestClient.RequestHeadersUriSpec) getSpec);
        when(getSpec.uri(any(String.class))).thenReturn((RestClient.RequestHeadersSpec) headersSpec);
        when(headersSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(eq(List.class))).thenReturn((List) scenario.apiSourceData());

        // Mock target tenant SqlSessionFactory
        when(dsManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(targetFactory.openSession()).thenReturn(sqlSession);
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

        CrossTenantQueryResult result = coordinator.queryViaApi(request);

        // Verify: REST API was called for source data
        verify(restClient).get();

        // Verify: target tenant's SqlSessionFactory was used for local data
        verify(dsManager).getSqlSessionFactory(scenario.targetTenant());
        verify(sqlSession).selectList(eq("crossTenant.selectLocalData"), any());

        // Verify: sourceData matches REST API response exactly (data identity)
        if (result.isSuccess()) {
            assertThat(result.getSourceData())
                    .as("sourceData should be exactly the REST API response, not mixed with local data")
                    .isEqualTo(scenario.apiSourceData());

            // Verify: targetData matches local data exactly
            assertThat(result.getTargetData())
                    .as("targetData should be exactly the local data, not mixed with API data")
                    .isEqualTo(scenario.localTargetData());
        }
    }
}
