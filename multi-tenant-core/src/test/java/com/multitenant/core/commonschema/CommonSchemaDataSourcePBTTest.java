package com.multitenant.core.commonschema;

import java.util.HashMap;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClient;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.saga.SagaManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Property 16: 공통 스키마 데이터 출처 기록
 * <p>
 * 임의의 공통 스키마 변경에 대해, 변경된 데이터에는 원본 테넌트와 대상 테넌트의
 * 출처 정보가 명확히 구분되어 기록되어야 한다.
 * </p>
 * <p>
 * 검증 방식:
 * - 임의의 CommonSchemaRequest를 생성하여 processSingleTransaction 호출
 * - ArgumentCaptor로 sqlSession.update()에 전달된 파라미터를 캡처
 * - 캡처된 파라미터에 sourceTenant, targetTenant, dataOriginSource, dataOriginTarget이
 *   요청의 원본/대상 테넌트 값과 일치하는지 검증
 * </p>
 * <b>Validates: Requirements 4.9</b>
 */
@Tag("Feature: multi-tenant-poc, Property 16: 공통 스키마 데이터 출처 기록")
class CommonSchemaDataSourcePBTTest {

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
    Arbitrary<ProvenanceScenario> provenanceScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                operationTypes(),
                parameterMaps()
        ).as((source, target, contractId, opType, params) -> {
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
            return new ProvenanceScenario(request);
        });
    }

    record ProvenanceScenario(CommonSchemaRequest request) {}

    // ── Property Test ──

    /**
     * Property 16: 공통 스키마 데이터 출처 기록
     * <p>
     * 임의의 공통 스키마 변경에 대해 processSingleTransaction 호출 시:
     * 1. sqlSession.update()에 전달된 파라미터에 sourceTenant이 요청의 sourceTenant과 일치
     * 2. sqlSession.update()에 전달된 파라미터에 targetTenant이 요청의 targetTenant과 일치
     * 3. dataOriginSource가 요청의 sourceTenant과 일치 (출처 구분)
     * 4. dataOriginTarget이 요청의 targetTenant과 일치 (출처 구분)
     * 5. contractId와 operationType도 정확히 기록됨
     * 6. 원본 요청의 parameters도 모두 포함됨
     * </p>
     * <b>Validates: Requirements 4.9</b>
     */
    @Property(tries = 100)
    @SuppressWarnings("unchecked")
    void commonSchemaChangeShouldRecordProvenanceInfo(
            @ForAll("provenanceScenarios") ProvenanceScenario scenario
    ) {
        // Setup mocks
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        SagaManager sagaManager = mock(SagaManager.class);
        RestClient.Builder restClientBuilder = mock(RestClient.Builder.class);
        RestClient restClient = mock(RestClient.class);
        when(restClientBuilder.build()).thenReturn(restClient);

        SqlSessionFactory sqlSessionFactory = mock(SqlSessionFactory.class);
        SqlSession sqlSession = mock(SqlSession.class);

        CommonSchemaRequest request = scenario.request();

        when(dataSourceManager.getSqlSessionFactory(request.getSourceTenant()))
                .thenReturn(sqlSessionFactory);
        when(sqlSessionFactory.openSession()).thenReturn(sqlSession);

        String expectedStatement = "commonSchema." + request.getOperationType();
        when(sqlSession.update(eq(expectedStatement), any(Map.class))).thenReturn(1);

        CommonSchemaProcessor processor = new CommonSchemaProcessor(
                dataSourceManager, sagaManager, restClientBuilder);

        // Execute
        CommonSchemaResult result = processor.processSingleTransaction(request);

        // Verify success
        assertThat(result.isSuccess())
                .as("processSingleTransaction should succeed")
                .isTrue();

        // Capture the params passed to sqlSession.update()
        ArgumentCaptor<Map<String, Object>> paramsCaptor =
                ArgumentCaptor.forClass((Class) Map.class);
        verify(sqlSession).update(eq(expectedStatement), paramsCaptor.capture());

        Map<String, Object> capturedParams = paramsCaptor.getValue();

        // 1. sourceTenant must match the request's sourceTenant
        assertThat(capturedParams)
                .as("Params should contain sourceTenant matching the request")
                .containsEntry("sourceTenant", request.getSourceTenant());

        // 2. targetTenant must match the request's targetTenant
        assertThat(capturedParams)
                .as("Params should contain targetTenant matching the request")
                .containsEntry("targetTenant", request.getTargetTenant());

        // 3. dataOriginSource must match the request's sourceTenant (provenance)
        assertThat(capturedParams)
                .as("Params should contain dataOriginSource for provenance tracking")
                .containsEntry("dataOriginSource", request.getSourceTenant());

        // 4. dataOriginTarget must match the request's targetTenant (provenance)
        assertThat(capturedParams)
                .as("Params should contain dataOriginTarget for provenance tracking")
                .containsEntry("dataOriginTarget", request.getTargetTenant());

        // 5. contractId and operationType must be recorded
        assertThat(capturedParams)
                .as("Params should contain contractId")
                .containsEntry("contractId", request.getContractId());
        assertThat(capturedParams)
                .as("Params should contain operationType")
                .containsEntry("operationType", request.getOperationType());

        // 6. Original request parameters must all be included
        if (request.getParameters() != null) {
            for (Map.Entry<String, Object> entry : request.getParameters().entrySet()) {
                assertThat(capturedParams)
                        .as("Params should contain original parameter: " + entry.getKey())
                        .containsEntry(entry.getKey(), entry.getValue());
            }
        }

        // 7. sourceTenant and targetTenant must be distinct (provenance clarity)
        assertThat(capturedParams.get("sourceTenant"))
                .as("sourceTenant and targetTenant must be different for clear provenance")
                .isNotEqualTo(capturedParams.get("targetTenant"));
    }
}
