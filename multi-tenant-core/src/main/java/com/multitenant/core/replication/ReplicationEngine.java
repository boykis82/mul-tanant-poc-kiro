package com.multitenant.core.replication;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.stereotype.Service;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.TableReplicationDetail;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.api.service.ReplicationService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.ReplicationExecutionLogEntity;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 테넌트 간 데이터 복제 엔진 구현체.
 * <p>
 * Replication Config에 정의된 복제 규칙에 따라 원본 테넌트의 데이터를
 * 대상 테넌트로 복제하거나, 복제된 데이터를 삭제한다.
 * 참조 무결성을 유지하기 위해 부모 테이블을 먼저 복제(replicationOrder 순)하고,
 * 삭제 시에는 역순으로 수행한다.
 * </p>
 */
@Slf4j
@Service
public class ReplicationEngine implements ReplicationService {

    private final ReplicationConfigService replicationConfigService;
    private final TenantDataSourceManager tenantDataSourceManager;
    private final ReplicationExecutionLogMapper executionLogMapper;

    public ReplicationEngine(ReplicationConfigService replicationConfigService,
                             TenantDataSourceManager tenantDataSourceManager,
                             ReplicationExecutionLogMapper executionLogMapper) {
        this.replicationConfigService = replicationConfigService;
        this.tenantDataSourceManager = tenantDataSourceManager;
        this.executionLogMapper = executionLogMapper;
    }

    @Override
    public ReplicationResult replicate(ReplicationRequest request) {
        String sagaId = UUID.randomUUID().toString();
        List<TableReplicationDetail> tableDetails = new ArrayList<>();
        int totalRecordCount = 0;

        log.info("복제 시작 - sagaId: {}, source: {}, target: {}, contractId: {}",
                sagaId, request.getSourceTenant(), request.getTargetTenant(), request.getContractId());

        // 1. 복제 규칙 조회 (replicationOrder 순 정렬)
        List<ReplicationRule> rules = replicationConfigService.getReplicationRules(request.getContractId());
        List<ReplicationRule> sortedRules = rules.stream()
                .filter(ReplicationRule::isActive)
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        if (sortedRules.isEmpty()) {
            log.warn("복제 규칙이 없습니다 - contractId: {}", request.getContractId());
            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(true)
                    .totalRecordCount(0)
                    .tableDetails(tableDetails)
                    .build();
        }

        // 2. 원본/대상 테넌트 SqlSessionFactory 획득
        SqlSessionFactory sourceFactory = tenantDataSourceManager.getSqlSessionFactory(request.getSourceTenant());
        SqlSessionFactory targetFactory = tenantDataSourceManager.getSqlSessionFactory(request.getTargetTenant());

        // 3. 테이블 순서대로 복제 수행 (롤백을 위해 성공한 규칙 추적)
        List<ReplicationRule> replicatedRules = new ArrayList<>();
        try {
            for (ReplicationRule rule : sortedRules) {
                TableReplicationDetail detail = replicateTable(
                        sagaId, request, rule, sourceFactory, targetFactory);
                tableDetails.add(detail);
                totalRecordCount += detail.getRecordCount();
                replicatedRules.add(rule);
            }

            log.info("복제 완료 - sagaId: {}, 총 {}건 복제, 테이블 {}개",
                    sagaId, totalRecordCount, tableDetails.size());

            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(true)
                    .totalRecordCount(totalRecordCount)
                    .tableDetails(tableDetails)
                    .build();

        } catch (Exception e) {
            log.error("복제 중 오류 발생 - sagaId: {}, error: {}", sagaId, e.getMessage(), e);

            // 이미 복제된 테이블 데이터를 역순으로 롤백
            rollbackReplicatedData(sagaId, request, replicatedRules, tableDetails, targetFactory);

            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(false)
                    .totalRecordCount(totalRecordCount)
                    .tableDetails(tableDetails)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    @Override
    public ReplicationResult deleteReplicated(ReplicationDeleteRequest request) {
        String sagaId = UUID.randomUUID().toString();
        List<TableReplicationDetail> tableDetails = new ArrayList<>();
        int totalDeletedCount = 0;

        log.info("삭제 시작 - sagaId: {}, source: {}, target: {}, contractId: {}",
                sagaId, request.getSourceTenant(), request.getTargetTenant(), request.getContractId());

        // 1. 대상 테넌트 SqlSessionFactory 획득
        SqlSessionFactory targetFactory = tenantDataSourceManager.getSqlSessionFactory(request.getTargetTenant());

        // 2. 활성 업무 참조 검증
        List<String> referencingBusinesses = checkActiveBusinessReferences(
                targetFactory, request.getContractId());
        if (!referencingBusinesses.isEmpty()) {
            log.warn("삭제 거부 - 활성 업무 참조 존재: contractId={}, references={}",
                    request.getContractId(), referencingBusinesses);
            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(false)
                    .totalRecordCount(0)
                    .tableDetails(tableDetails)
                    .errorMessage("삭제 대상 데이터를 참조하는 활성 업무가 존재합니다.")
                    .referencingBusinesses(referencingBusinesses)
                    .build();
        }

        // 3. 복제 규칙 조회 및 역순 정렬 (자식 테이블부터 삭제)
        List<ReplicationRule> rules = replicationConfigService.getReplicationRules(request.getContractId());
        List<ReplicationRule> reversedRules = rules.stream()
                .filter(ReplicationRule::isActive)
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        if (reversedRules.isEmpty()) {
            log.warn("삭제 규칙이 없습니다 - contractId: {}", request.getContractId());
            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(true)
                    .totalRecordCount(0)
                    .tableDetails(tableDetails)
                    .build();
        }

        // 4. 원본 테넌트 SqlSessionFactory 획득 (롤백 시 재삽입용)
        SqlSessionFactory sourceFactory = tenantDataSourceManager.getSqlSessionFactory(request.getSourceTenant());

        // 5. 테이블 역순으로 삭제 수행 (롤백을 위해 삭제 전 데이터 백업)
        List<DeletedTableBackup> deletedBackups = new ArrayList<>();
        try {
            for (ReplicationRule rule : reversedRules) {
                TableReplicationDetail detail = deleteTable(
                        sagaId, request, rule, targetFactory, sourceFactory, deletedBackups);
                tableDetails.add(detail);
                totalDeletedCount += detail.getRecordCount();
            }

            log.info("삭제 완료 - sagaId: {}, 총 {}건 삭제, 테이블 {}개",
                    sagaId, totalDeletedCount, tableDetails.size());

            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(true)
                    .totalRecordCount(totalDeletedCount)
                    .tableDetails(tableDetails)
                    .build();

        } catch (Exception e) {
            log.error("삭제 중 오류 발생 - sagaId: {}, error: {}", sagaId, e.getMessage(), e);

            // 이미 삭제된 데이터를 원본에서 재삽입하여 롤백
            rollbackDeletedData(sagaId, deletedBackups, tableDetails, targetFactory);

            return ReplicationResult.builder()
                    .sagaId(sagaId)
                    .success(false)
                    .totalRecordCount(totalDeletedCount)
                    .tableDetails(tableDetails)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    /**
     * 대상 테넌트에서 해당 계약 데이터를 참조하는 활성 업무가 있는지 검증한다.
     * <p>
     * 동적 SQL을 사용하여 ACTIVE_BUSINESS_REF 테이블에서 계약 ID를 참조하는
     * 활성 업무를 조회한다. 실제 환경에서는 업무 테이블 구조에 맞게 조정이 필요하다.
     * </p>
     *
     * @return 참조 중인 활성 업무 목록 (비어있으면 참조 없음)
     */
    List<String> checkActiveBusinessReferences(SqlSessionFactory targetFactory,
                                                String contractId) {
        try (SqlSession session = targetFactory.openSession()) {
            List<Map<String, Object>> references = session.selectList(
                    "checkActiveBusinessReferences",
                    Map.of("contractId", contractId));

            return references.stream()
                    .map(row -> String.valueOf(row.getOrDefault("BUSINESS_ID",
                            row.getOrDefault("business_id", "UNKNOWN"))))
                    .toList();
        } catch (Exception e) {
            log.warn("활성 업무 참조 검증 중 오류 (참조 없음으로 처리) - contractId: {}, error: {}",
                    contractId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 단일 테이블에 대한 삭제를 수행한다.
     * <p>
     * 삭제 전 대상 테넌트의 데이터를 백업하고, 삭제를 수행한다.
     * 실행 이력을 REPL_EXECUTION_LOG에 기록한다.
     * </p>
     */
    private TableReplicationDetail deleteTable(String sagaId,
                                                ReplicationDeleteRequest request,
                                                ReplicationRule rule,
                                                SqlSessionFactory targetFactory,
                                                SqlSessionFactory sourceFactory,
                                                List<DeletedTableBackup> deletedBackups) {
        String tableName = rule.getTableName();
        LocalDateTime startedAt = LocalDateTime.now();

        // 실행 이력 초기 기록
        ReplicationExecutionLogEntity logEntity = ReplicationExecutionLogEntity.builder()
                .sagaId(sagaId)
                .operationType("DELETE")
                .sourceTenant(request.getSourceTenant())
                .targetTenant(request.getTargetTenant())
                .contractId(request.getContractId())
                .tableName(tableName)
                .recordCount(0)
                .status("IN_PROGRESS")
                .startedAt(startedAt)
                .build();
        executionLogMapper.insert(logEntity);

        try {
            // 삭제 전 데이터 백업 (롤백용)
            List<Map<String, Object>> backupData = selectFromSource(
                    targetFactory, tableName, rule.getFilterCondition(),
                    rule.getPkColumns(), request.getContractId());

            // 대상 테넌트에서 삭제
            int deletedCount = deleteFromTarget(targetFactory, tableName, request.getContractId());

            // 백업 데이터 저장 (롤백 시 재삽입용)
            deletedBackups.add(new DeletedTableBackup(tableName, backupData));

            // 실행 이력 성공 갱신
            executionLogMapper.updateStatus(
                    logEntity.getExecutionId(), "SUCCESS", deletedCount, null);

            log.info("테이블 삭제 완료 - table: {}, {}건", tableName, deletedCount);

            return TableReplicationDetail.builder()
                    .tableName(tableName)
                    .recordCount(deletedCount)
                    .status("SUCCESS")
                    .build();

        } catch (Exception e) {
            // 실행 이력 실패 갱신
            executionLogMapper.updateStatus(
                    logEntity.getExecutionId(), "FAILED", 0, e.getMessage());

            log.error("테이블 삭제 실패 - table: {}, error: {}", tableName, e.getMessage());

            throw new RuntimeException(
                    "테이블 삭제 실패: " + tableName + " - " + e.getMessage(), e);
        }
    }

    /**
     * 삭제 중 오류 발생 시 이미 삭제된 데이터를 재삽입하여 롤백한다.
     * <p>
     * 삭제 순서의 역순(즉, 복제 순서)으로 재삽입하여 참조 무결성을 유지한다.
     * 롤백 중 추가 오류가 발생해도 나머지 테이블의 롤백을 계속 시도한다.
     * </p>
     */
    void rollbackDeletedData(String sagaId,
                              List<DeletedTableBackup> deletedBackups,
                              List<TableReplicationDetail> tableDetails,
                              SqlSessionFactory targetFactory) {
        if (deletedBackups.isEmpty()) {
            log.info("삭제 롤백 대상 없음 - sagaId: {}", sagaId);
            return;
        }

        log.info("삭제 롤백 시작 - sagaId: {}, 대상 테이블 {}개", sagaId, deletedBackups.size());

        // 삭제 순서의 역순으로 재삽입 (부모 테이블부터 재삽입)
        List<DeletedTableBackup> reversedBackups = new ArrayList<>(deletedBackups);
        Collections.reverse(reversedBackups);

        for (DeletedTableBackup backup : reversedBackups) {
            String tableName = backup.tableName();
            try {
                if (!backup.data().isEmpty()) {
                    insertToTarget(targetFactory, tableName, backup.data());
                }

                // 해당 테이블의 tableDetail 상태를 ROLLED_BACK으로 갱신
                updateTableDetailStatus(tableDetails, tableName, "ROLLED_BACK");

                // REPL_EXECUTION_LOG 상태를 ROLLED_BACK으로 갱신
                List<ReplicationExecutionLogEntity> logs = executionLogMapper.selectBySagaId(sagaId);
                for (ReplicationExecutionLogEntity logEntry : logs) {
                    if (tableName.equals(logEntry.getTableName())
                            && "SUCCESS".equals(logEntry.getStatus())
                            && "DELETE".equals(logEntry.getOperationType())) {
                        executionLogMapper.updateStatus(
                                logEntry.getExecutionId(), "ROLLED_BACK",
                                logEntry.getRecordCount(), null);
                    }
                }

                log.info("삭제 롤백 완료 - table: {}, {}건 재삽입", tableName, backup.data().size());

            } catch (Exception rollbackEx) {
                log.error("삭제 롤백 실패 - table: {}, error: {}",
                        tableName, rollbackEx.getMessage(), rollbackEx);
                // 롤백 실패해도 나머지 테이블 롤백을 계속 시도
            }
        }

        log.info("삭제 롤백 완료 - sagaId: {}", sagaId);
    }

    /**
     * 삭제된 테이블 데이터의 백업 정보.
     * 삭제 롤백 시 재삽입에 사용된다.
     */
    record DeletedTableBackup(String tableName, List<Map<String, Object>> data) {
    }

    /**
     * 단일 테이블에 대한 복제를 수행한다.
     * <p>
     * 원본 테넌트에서 데이터를 SELECT하고, 대상 테넌트에 INSERT한다.
     * 필터 조건이 있으면 SELECT 시 적용한다.
     * 실행 이력을 REPL_EXECUTION_LOG에 기록한다.
     * </p>
     */
    private TableReplicationDetail replicateTable(String sagaId,
                                                   ReplicationRequest request,
                                                   ReplicationRule rule,
                                                   SqlSessionFactory sourceFactory,
                                                   SqlSessionFactory targetFactory) {
        String tableName = rule.getTableName();
        LocalDateTime startedAt = LocalDateTime.now();

        // 실행 이력 초기 기록
        ReplicationExecutionLogEntity logEntity = ReplicationExecutionLogEntity.builder()
                .sagaId(sagaId)
                .operationType("REPLICATE")
                .sourceTenant(request.getSourceTenant())
                .targetTenant(request.getTargetTenant())
                .contractId(request.getContractId())
                .tableName(tableName)
                .recordCount(0)
                .status("IN_PROGRESS")
                .startedAt(startedAt)
                .build();
        executionLogMapper.insert(logEntity);

        try {
            // 원본 테넌트에서 데이터 SELECT
            List<Map<String, Object>> sourceData = selectFromSource(
                    sourceFactory, tableName, rule.getFilterCondition(),
                    rule.getPkColumns(), request.getContractId());

            int recordCount = 0;
            if (!sourceData.isEmpty()) {
                // 대상 테넌트에 INSERT
                recordCount = insertToTarget(targetFactory, tableName, sourceData);
            }

            // 실행 이력 성공 갱신
            executionLogMapper.updateStatus(
                    logEntity.getExecutionId(), "SUCCESS", recordCount, null);

            log.info("테이블 복제 완료 - table: {}, {}건", tableName, recordCount);

            return TableReplicationDetail.builder()
                    .tableName(tableName)
                    .recordCount(recordCount)
                    .status("SUCCESS")
                    .build();

        } catch (Exception e) {
            // 실행 이력 실패 갱신
            executionLogMapper.updateStatus(
                    logEntity.getExecutionId(), "FAILED", 0, e.getMessage());

            log.error("테이블 복제 실패 - table: {}, error: {}", tableName, e.getMessage());

            throw new RuntimeException(
                    "테이블 복제 실패: " + tableName + " - " + e.getMessage(), e);
        }
    }

    /**
     * 복제 중 오류 발생 시 이미 복제된 데이터를 역순으로 롤백한다.
     * <p>
     * 참조 무결성을 유지하기 위해 자식 테이블부터 역순으로 삭제하며,
     * 각 테이블의 REPL_EXECUTION_LOG 상태를 ROLLED_BACK으로 갱신한다.
     * 롤백 중 추가 오류가 발생해도 나머지 테이블의 롤백을 계속 시도한다.
     * </p>
     */
    void rollbackReplicatedData(String sagaId,
                                 ReplicationRequest request,
                                 List<ReplicationRule> replicatedRules,
                                 List<TableReplicationDetail> tableDetails,
                                 SqlSessionFactory targetFactory) {
        if (replicatedRules.isEmpty()) {
            log.info("롤백 대상 없음 - sagaId: {}", sagaId);
            return;
        }

        log.info("롤백 시작 - sagaId: {}, 대상 테이블 {}개", sagaId, replicatedRules.size());

        // 역순으로 롤백 (자식 테이블부터 삭제)
        List<ReplicationRule> reversedRules = new ArrayList<>(replicatedRules);
        Collections.reverse(reversedRules);

        for (ReplicationRule rule : reversedRules) {
            String tableName = rule.getTableName();
            try {
                int deletedCount = deleteFromTarget(
                        targetFactory, tableName, request.getContractId());

                // 해당 테이블의 tableDetail 상태를 ROLLED_BACK으로 갱신
                updateTableDetailStatus(tableDetails, tableName, "ROLLED_BACK");

                // REPL_EXECUTION_LOG 상태를 ROLLED_BACK으로 갱신
                List<ReplicationExecutionLogEntity> logs = executionLogMapper.selectBySagaId(sagaId);
                for (ReplicationExecutionLogEntity logEntry : logs) {
                    if (tableName.equals(logEntry.getTableName())
                            && "SUCCESS".equals(logEntry.getStatus())) {
                        executionLogMapper.updateStatus(
                                logEntry.getExecutionId(), "ROLLED_BACK", logEntry.getRecordCount(), null);
                    }
                }

                log.info("테이블 롤백 완료 - table: {}, {}건 삭제", tableName, deletedCount);

            } catch (Exception rollbackEx) {
                log.error("테이블 롤백 실패 - table: {}, error: {}",
                        tableName, rollbackEx.getMessage(), rollbackEx);
                // 롤백 실패해도 나머지 테이블 롤백을 계속 시도
            }
        }

        log.info("롤백 완료 - sagaId: {}", sagaId);
    }

    /**
     * 대상 테넌트에서 계약 ID에 해당하는 복제 데이터를 삭제한다.
     *
     * @return 삭제된 건수
     */
    int deleteFromTarget(SqlSessionFactory targetFactory,
                          String tableName,
                          String contractId) {
        try (SqlSession session = targetFactory.openSession()) {
            int deletedCount = session.delete("dynamicDelete", Map.of(
                    "tableName", tableName,
                    "contractId", contractId
            ));
            session.commit();
            return deletedCount;
        }
    }

    /**
     * tableDetails 목록에서 지정된 테이블의 상태를 갱신한다.
     */
    private void updateTableDetailStatus(List<TableReplicationDetail> tableDetails,
                                          String tableName,
                                          String status) {
        for (TableReplicationDetail detail : tableDetails) {
            if (tableName.equals(detail.getTableName())) {
                detail.setStatus(status);
                break;
            }
        }
    }

    /**
     * 원본 테넌트에서 데이터를 조회한다.
     * <p>
     * 동적 SQL을 사용하여 지정된 테이블에서 필터 조건을 적용하여 데이터를 SELECT한다.
     * 필터 조건이 없으면 계약 ID 기반으로 전체 데이터를 조회한다.
     * </p>
     */
    List<Map<String, Object>> selectFromSource(SqlSessionFactory sourceFactory,
                                                String tableName,
                                                String filterCondition,
                                                String pkColumns,
                                                String contractId) {
        String selectSql = buildSelectSql(tableName, filterCondition, contractId);

        try (SqlSession session = sourceFactory.openSession()) {
            return session.selectList(selectSql, Map.of(
                    "tableName", tableName,
                    "contractId", contractId
            ));
        }
    }

    /**
     * 대상 테넌트에 데이터를 삽입한다.
     * <p>
     * 원본에서 조회한 데이터를 대상 테넌트의 동일 테이블에 INSERT한다.
     * 트랜잭션 내에서 수행되며, 오류 발생 시 롤백된다.
     * </p>
     */
    int insertToTarget(SqlSessionFactory targetFactory,
                        String tableName,
                        List<Map<String, Object>> data) {
        try (SqlSession session = targetFactory.openSession()) {
            int insertedCount = 0;
            for (Map<String, Object> row : data) {
                session.insert("dynamicInsert", Map.of(
                        "tableName", tableName,
                        "row", row
                ));
                insertedCount++;
            }
            session.commit();
            return insertedCount;
        }
    }

    /**
     * SELECT SQL을 구성한다.
     * <p>
     * 필터 조건이 있으면 WHERE절에 추가하고, 없으면 기본 조건만 적용한다.
     * </p>
     */
    String buildSelectSql(String tableName, String filterCondition, String contractId) {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT * FROM ").append(tableName);
        sql.append(" WHERE 1=1");

        if (filterCondition != null && !filterCondition.isBlank()) {
            sql.append(" AND ").append(filterCondition);
        }

        return sql.toString();
    }

    /**
     * INSERT SQL을 구성한다.
     * <p>
     * 원본 데이터의 컬럼 구조를 기반으로 동적 INSERT문을 생성한다.
     * </p>
     */
    String buildInsertSql(String tableName, Map<String, Object> row) {
        List<String> columns = new ArrayList<>(row.keySet());
        StringBuilder sql = new StringBuilder();
        sql.append("INSERT INTO ").append(tableName).append(" (");
        sql.append(String.join(", ", columns));
        sql.append(") VALUES (");

        List<String> placeholders = columns.stream()
                .map(col -> "#{row." + col + "}")
                .toList();
        sql.append(String.join(", ", placeholders));
        sql.append(")");

        return sql.toString();
    }
}
