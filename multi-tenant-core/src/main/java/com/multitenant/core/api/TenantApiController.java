package com.multitenant.core.api;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.multitenant.internal.datasource.TenantDataSourceManager;

import lombok.extern.slf4j.Slf4j;

/**
 * 옵션 2 (REST API 호출 방식) 원본 테넌트 API 엔드포인트.
 * <p>
 * CrossTenantCoordinator와 CommonSchemaProcessor가 REST_API 옵션 사용 시
 * 이 엔드포인트를 호출하여 원본 테넌트의 데이터를 조회하거나 변경한다.
 * </p>
 *
 * <ul>
 *   <li>GET /api/tenants/{tenantId}/contracts/{contractId}/data - 계약 데이터 조회</li>
 *   <li>POST /api/tenants/{tenantId}/operations/{operationName} - 오퍼레이션 실행</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/tenants")
public class TenantApiController {

    private final TenantDataSourceManager tenantDataSourceManager;

    public TenantApiController(TenantDataSourceManager tenantDataSourceManager) {
        this.tenantDataSourceManager = tenantDataSourceManager;
    }

    /**
     * 특정 테넌트의 계약 데이터를 조회한다.
     * <p>
     * CrossTenantCoordinator.querySourceDataViaApi()에서 호출하는 엔드포인트.
     * 원본 테넌트의 SqlSessionFactory를 사용하여 MyBatis 쿼리를 실행한다.
     * </p>
     *
     * @param tenantId   테넌트 식별자
     * @param contractId 계약 ID
     * @param queryType  조회 유형 (기본값: DEFAULT)
     * @return 조회 결과 목록
     */
    @GetMapping("/{tenantId}/contracts/{contractId}/data")
    public ResponseEntity<List<Map<String, Object>>> queryContractData(
            @PathVariable String tenantId,
            @PathVariable String contractId,
            @RequestParam(defaultValue = "DEFAULT") String queryType) {

        log.info("테넌트 API 데이터 조회 - tenantId: {}, contractId: {}, queryType: {}",
                tenantId, contractId, queryType);

        try {
            SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);

            Map<String, Object> params = new HashMap<>();
            params.put("contractId", contractId);
            params.put("queryType", queryType);
            params.put("tenantId", tenantId);

            String statement = "tenantApi.selectContractData";

            try (SqlSession session = factory.openSession()) {
                List<Map<String, Object>> result = session.selectList(statement, params);
                log.info("테넌트 API 데이터 조회 완료 - tenantId: {}, contractId: {}, 건수: {}",
                        tenantId, contractId, result.size());
                return ResponseEntity.ok(result);
            }

        } catch (IllegalArgumentException e) {
            log.error("테넌트 API 데이터 조회 실패 - 테넌트 미등록: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Collections.emptyList());
        } catch (Exception e) {
            log.error("테넌트 API 데이터 조회 실패 - tenantId: {}, contractId: {}",
                    tenantId, contractId, e);
            return ResponseEntity.internalServerError().body(Collections.emptyList());
        }
    }

    /**
     * 특정 테넌트에서 오퍼레이션을 실행한다.
     * <p>
     * CrossTenantCoordinator.executeRestApiOperation() 및
     * CommonSchemaProcessor.executeRestApiTenantOperation()에서 호출하는 엔드포인트.
     * 원본 테넌트의 SqlSessionFactory를 사용하여 MyBatis update 문을 실행한다.
     * </p>
     *
     * @param tenantId      테넌트 식별자
     * @param operationName 오퍼레이션 이름 (MyBatis statement ID에 매핑)
     * @param parameters    오퍼레이션 파라미터
     * @return 실행 결과 (affected 건수 포함)
     */
    @PostMapping("/{tenantId}/operations/{operationName}")
    public ResponseEntity<Map<String, Object>> executeOperation(
            @PathVariable String tenantId,
            @PathVariable String operationName,
            @RequestBody(required = false) Map<String, Object> parameters) {

        log.info("테넌트 API 오퍼레이션 실행 - tenantId: {}, operation: {}", tenantId, operationName);

        try {
            SqlSessionFactory factory = tenantDataSourceManager.getSqlSessionFactory(tenantId);

            Map<String, Object> params = parameters != null
                    ? new HashMap<>(parameters) : new HashMap<>();
            params.put("tenantId", tenantId);

            String statement = "tenantApi." + operationName;

            try (SqlSession session = factory.openSession()) {
                int affected = session.update(statement, params);
                session.commit();

                Map<String, Object> result = new HashMap<>();
                result.put("success", true);
                result.put("affected", affected);
                result.put("tenantId", tenantId);
                result.put("operationName", operationName);

                log.info("테넌트 API 오퍼레이션 완료 - tenantId: {}, operation: {}, affected: {}건",
                        tenantId, operationName, affected);
                return ResponseEntity.ok(result);
            }

        } catch (IllegalArgumentException e) {
            log.error("테넌트 API 오퍼레이션 실패 - 테넌트 미등록: {}", e.getMessage());
            return ResponseEntity.badRequest().body(
                    Map.of("success", false, "error", "테넌트 미등록: " + e.getMessage()));
        } catch (Exception e) {
            log.error("테넌트 API 오퍼레이션 실패 - tenantId: {}, operation: {}",
                    tenantId, operationName, e);
            return ResponseEntity.internalServerError().body(
                    Map.of("success", false, "error", "오퍼레이션 실패: " + e.getMessage()));
        }
    }
}
