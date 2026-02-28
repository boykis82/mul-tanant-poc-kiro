package com.multitenant.core.api;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.multitenant.internal.datasource.TenantDataSourceManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantApiControllerTest {

    @Mock
    private TenantDataSourceManager tenantDataSourceManager;
    @Mock
    private SqlSessionFactory sqlSessionFactory;
    @Mock
    private SqlSession sqlSession;

    private TenantApiController controller;

    @BeforeEach
    void setUp() {
        controller = new TenantApiController(tenantDataSourceManager);
    }

    // ── queryContractData 테스트 ──

    @Nested
    @DisplayName("GET /api/tenants/{tenantId}/contracts/{contractId}/data")
    class QueryContractDataTests {

        @Test
        @DisplayName("정상 조회 시 데이터를 반환한다")
        void shouldReturnDataOnSuccess() {
            List<Map<String, Object>> mockData = List.of(
                    Map.of("contractId", "C001", "name", "계약1"));

            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenReturn(sqlSession);
            doReturn(mockData).when(sqlSession).selectList(eq("tenantApi.selectContractData"),
                    argThat(params -> "C001".equals(((Map<?, ?>) params).get("contractId"))));

            ResponseEntity<List<Map<String, Object>>> response =
                    controller.queryContractData("tenantA", "C001", "CONTRACT");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).hasSize(1);
            assertThat(response.getBody().getFirst()).containsEntry("contractId", "C001");
        }

        @Test
        @DisplayName("기본 queryType은 DEFAULT이다")
        void shouldUseDefaultQueryType() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.selectList(anyString(), argThat(params ->
                    "DEFAULT".equals(((Map<?, ?>) params).get("queryType")))))
                    .thenReturn(Collections.emptyList());

            ResponseEntity<List<Map<String, Object>>> response =
                    controller.queryContractData("tenantA", "C001", "DEFAULT");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isEmpty();
        }

        @Test
        @DisplayName("미등록 테넌트 조회 시 400을 반환한다")
        void shouldReturn400ForUnregisteredTenant() {
            when(tenantDataSourceManager.getSqlSessionFactory("unknown"))
                    .thenThrow(new IllegalArgumentException("등록되지 않은 테넌트입니다: unknown"));

            ResponseEntity<List<Map<String, Object>>> response =
                    controller.queryContractData("unknown", "C001", "DEFAULT");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("내부 오류 시 500을 반환한다")
        void shouldReturn500OnInternalError() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenThrow(new RuntimeException("DB 연결 실패"));

            ResponseEntity<List<Map<String, Object>>> response =
                    controller.queryContractData("tenantA", "C001", "DEFAULT");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    // ── executeOperation 테스트 ──

    @Nested
    @DisplayName("POST /api/tenants/{tenantId}/operations/{operationName}")
    class ExecuteOperationTests {

        @Test
        @DisplayName("정상 오퍼레이션 실행 시 결과를 반환한다")
        void shouldReturnResultOnSuccess() {
            Map<String, Object> params = new HashMap<>();
            params.put("amount", 1000);

            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(eq("tenantApi.updateBalance"), argThat(p ->
                    "tenantA".equals(((Map<?, ?>) p).get("tenantId")))))
                    .thenReturn(1);

            ResponseEntity<Map<String, Object>> response =
                    controller.executeOperation("tenantA", "updateBalance", params);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody())
                    .containsEntry("success", true)
                    .containsEntry("affected", 1)
                    .containsEntry("tenantId", "tenantA")
                    .containsEntry("operationName", "updateBalance");
            verify(sqlSession).commit();
        }

        @Test
        @DisplayName("파라미터 없이 오퍼레이션을 실행할 수 있다")
        void shouldHandleNullParameters() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenReturn(sqlSession);
            when(sqlSession.update(anyString(), argThat(p ->
                    "tenantA".equals(((Map<?, ?>) p).get("tenantId")))))
                    .thenReturn(0);

            ResponseEntity<Map<String, Object>> response =
                    controller.executeOperation("tenantA", "resetStatus", null);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("success", true);
        }

        @Test
        @DisplayName("미등록 테넌트 오퍼레이션 시 400을 반환한다")
        void shouldReturn400ForUnregisteredTenant() {
            when(tenantDataSourceManager.getSqlSessionFactory("unknown"))
                    .thenThrow(new IllegalArgumentException("등록되지 않은 테넌트입니다: unknown"));

            ResponseEntity<Map<String, Object>> response =
                    controller.executeOperation("unknown", "updateBalance", Map.of());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsEntry("success", false);
        }

        @Test
        @DisplayName("내부 오류 시 500을 반환한다")
        void shouldReturn500OnInternalError() {
            when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sqlSessionFactory);
            when(sqlSessionFactory.openSession()).thenThrow(new RuntimeException("DB 오류"));

            ResponseEntity<Map<String, Object>> response =
                    controller.executeOperation("tenantA", "updateBalance", Map.of());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).containsEntry("success", false);
        }
    }
}
