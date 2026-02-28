package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.ReplicationExecutionLogEntity;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicationEngineTest {

    @Mock
    private ReplicationConfigService replicationConfigService;
    @Mock
    private TenantDataSourceManager tenantDataSourceManager;
    @Mock
    private ReplicationExecutionLogMapper executionLogMapper;
    @Mock
    private SqlSessionFactory sourceFactory;
    @Mock
    private SqlSessionFactory targetFactory;
    @Mock
    private SqlSession sourceSession;
    @Mock
    private SqlSession targetSession;

    private ReplicationEngine engine;

    @BeforeEach
    void setUp() {
        engine = new ReplicationEngine(replicationConfigService, tenantDataSourceManager, executionLogMapper);
    }

    private ReplicationRequest createRequest() {
        return ReplicationRequest.builder()
                .sourceTenant("tenantA")
                .targetTenant("tenantB")
                .contractId("C001")
                .consentType("BUSINESS_PROCESSING")
                .build();
    }

    private ReplicationRule createRule(String tableName, int order) {
        return ReplicationRule.builder()
                .configId((long) order)
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns("ID")
                .active(true)
                .build();
    }

    private ReplicationRule createRuleWithFilter(String tableName, int order, String filter) {
        return ReplicationRule.builder()
                .configId((long) order)
                .tableName(tableName)
                .replicationOrder(order)
                .filterCondition(filter)
                .pkColumns("ID")
                .active(true)
                .build();
    }

    private ReplicationRule createRuleWithParent(String tableName, int order,
                                                  String parentTable, String parentFkColumn) {
        return ReplicationRule.builder()
                .configId((long) order)
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns("ID")
                .parentTable(parentTable)
                .parentFkColumn(parentFkColumn)
                .active(true)
                .build();
    }

    // ── replicate: 정상 흐름 ──

    @Test
    @DisplayName("replicate: 복제 규칙이 없으면 빈 결과를 반환한다")
    void replicate_noRules_returnsEmptyResult() {
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(List.of());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isZero();
        assertThat(result.getTableDetails()).isEmpty();
        assertThat(result.getSagaId()).isNotNull();
    }

    @Test
    @DisplayName("replicate: 단일 테이블 복제가 정상 수행된다")
    void replicate_singleTable_success() {
        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> sourceData = List.of(
                Map.of("ID", 1, "NAME", "계약1"),
                Map.of("ID", 2, "NAME", "계약2")
        );
        doReturn(sourceData).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(0).getRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("SUCCESS");

        // 실행 이력 기록 확인
        verify(executionLogMapper).insert(any(ReplicationExecutionLogEntity.class));
        verify(executionLogMapper).updateStatus(any(), eq("SUCCESS"), eq(2), eq(null));
    }

    @Test
    @DisplayName("replicate: 복수 테이블이 replicationOrder 순서대로 복제된다")
    void replicate_multipleTables_orderedByReplicationOrder() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT_DETAIL", 2),
                createRule("CONTRACT", 1),
                createRule("CONTRACT_OPTION", 3)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> data = List.of(Map.of("ID", 1));
        doReturn(data).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(3);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(1).getTableName()).isEqualTo("CONTRACT_DETAIL");
        assertThat(result.getTableDetails().get(2).getTableName()).isEqualTo("CONTRACT_OPTION");
    }

    @Test
    @DisplayName("replicate: 부모 테이블이 자식 테이블보다 먼저 복제된다 (참조 무결성)")
    void replicate_parentTableReplicatedBeforeChild() {
        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRuleWithParent("CONTRACT", 2, "CUSTOMER", "CUSTOMER_ID"),
                createRuleWithParent("CONTRACT_DETAIL", 3, "CONTRACT", "CONTRACT_ID")
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> data = List.of(Map.of("ID", 1));
        doReturn(data).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(3);
        // 부모 → 자식 순서 확인
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CUSTOMER");
        assertThat(result.getTableDetails().get(1).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(2).getTableName()).isEqualTo("CONTRACT_DETAIL");
    }

    // ── replicate: 빈 데이터 ──

    @Test
    @DisplayName("replicate: 원본 데이터가 없으면 0건으로 성공 처리된다")
    void replicate_emptySourceData_successWithZeroRecords() {
        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);

        when(sourceSession.selectList(anyString(), any())).thenReturn(List.of());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isZero();
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getRecordCount()).isZero();
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("SUCCESS");

        // 대상 테넌트 세션은 열리지 않아야 함
        verify(targetFactory, never()).openSession();
    }

    // ── replicate: 필터 조건 ──

    @Test
    @DisplayName("replicate: 필터 조건이 SELECT SQL에 반영된다")
    void replicate_filterConditionApplied() {
        String filterCondition = "STATUS = 'ACTIVE'";
        String sql = engine.buildSelectSql("CONTRACT", filterCondition, "C001");

        assertThat(sql).contains("SELECT * FROM CONTRACT");
        assertThat(sql).contains("AND STATUS = 'ACTIVE'");
    }

    @Test
    @DisplayName("replicate: 필터 조건이 없으면 기본 조건만 적용된다")
    void replicate_noFilterCondition() {
        String sql = engine.buildSelectSql("CONTRACT", null, "C001");

        assertThat(sql).contains("SELECT * FROM CONTRACT");
        assertThat(sql).contains("WHERE 1=1");
        assertThat(sql).doesNotContain("AND ");
    }

    @Test
    @DisplayName("replicate: 빈 필터 조건은 무시된다")
    void replicate_blankFilterConditionIgnored() {
        String sql = engine.buildSelectSql("CONTRACT", "   ", "C001");

        assertThat(sql).contains("SELECT * FROM CONTRACT");
        assertThat(sql).doesNotContain("AND ");
    }

    // ── replicate: 실행 이력 기록 ──

    @Test
    @DisplayName("replicate: 각 테이블 복제 시 REPL_EXECUTION_LOG에 이력이 기록된다")
    void replicate_executionLogRecorded() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> data = List.of(Map.of("ID", 1));
        doReturn(data).when(sourceSession).selectList(anyString(), any());

        engine.replicate(createRequest());

        // 2개 테이블 × (insert + updateStatus) = 4회 호출
        ArgumentCaptor<ReplicationExecutionLogEntity> insertCaptor =
                ArgumentCaptor.forClass(ReplicationExecutionLogEntity.class);
        verify(executionLogMapper, times(2)).insert(insertCaptor.capture());

        List<ReplicationExecutionLogEntity> insertedLogs = insertCaptor.getAllValues();
        assertThat(insertedLogs.get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(insertedLogs.get(0).getOperationType()).isEqualTo("REPLICATE");
        assertThat(insertedLogs.get(0).getSourceTenant()).isEqualTo("tenantA");
        assertThat(insertedLogs.get(0).getTargetTenant()).isEqualTo("tenantB");
        assertThat(insertedLogs.get(0).getContractId()).isEqualTo("C001");
        assertThat(insertedLogs.get(1).getTableName()).isEqualTo("CONTRACT_DETAIL");

        verify(executionLogMapper, times(2)).updateStatus(any(), eq("SUCCESS"), eq(1), eq(null));
    }

    // ── replicate: 오류 처리 ──

    @Test
    @DisplayName("replicate: 복제 중 오류 발생 시 이미 복제된 데이터를 롤백하고 실패 결과를 반환한다")
    void replicate_errorDuringReplication_rollsBackAndReturnsFailure() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);

        // 첫 번째 테이블은 성공, 두 번째 테이블에서 오류
        doReturn(List.of(Map.of("ID", 1))).doThrow(new RuntimeException("DB 연결 오류"))
                .when(sourceSession).selectList(anyString(), any());
        // openSession: 첫 번째 복제용 + 롤백용
        SqlSession rollbackSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(targetSession, rollbackSession);
        when(rollbackSession.delete(anyString(), any())).thenReturn(1);

        // selectBySagaId for rollback log update
        ReplicationExecutionLogEntity logEntry = ReplicationExecutionLogEntity.builder()
                .executionId(100L)
                .tableName("CONTRACT")
                .status("SUCCESS")
                .recordCount(1)
                .build();
        when(executionLogMapper.selectBySagaId(anyString())).thenReturn(List.of(logEntry));

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("DB 연결 오류");
        // 첫 번째 테이블은 롤백되어 ROLLED_BACK 상태
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("ROLLED_BACK");

        // 롤백 시 deleteFromTarget 호출 확인
        verify(rollbackSession).delete(eq("dynamicDelete"), any());
        verify(rollbackSession).commit();

        // REPL_EXECUTION_LOG에 ROLLED_BACK 상태 갱신 확인
        verify(executionLogMapper).updateStatus(eq(100L), eq("ROLLED_BACK"), eq(1), eq(null));
    }

    @Test
    @DisplayName("replicate: 오류 발생 시 실행 이력에 FAILED 상태가 기록된다")
    void replicate_errorRecordedInExecutionLog() {
        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(sourceSession.selectList(anyString(), any()))
                .thenThrow(new RuntimeException("조회 실패"));

        // 롤백 대상 없음 (첫 번째 테이블에서 실패했으므로)
        engine.replicate(createRequest());

        verify(executionLogMapper).updateStatus(any(), eq("FAILED"), eq(0), eq("조회 실패"));
    }

    // ── replicate: 롤백 시나리오 ──

    @Test
    @DisplayName("replicate: 복수 테이블 복제 중 오류 시 역순으로 롤백한다")
    void replicate_multipleTablesError_rollsBackInReverseOrder() {
        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRule("CONTRACT", 2),
                createRule("CONTRACT_DETAIL", 3)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);

        // 첫 2개 테이블 성공, 3번째에서 오류
        doReturn(List.of(Map.of("ID", 1)))
                .doReturn(List.of(Map.of("ID", 2)))
                .doThrow(new RuntimeException("3번째 테이블 오류"))
                .when(sourceSession).selectList(anyString(), any());

        // 복제용 세션 2개 + 롤백용 세션 2개
        SqlSession rollbackSession1 = mock(SqlSession.class);
        SqlSession rollbackSession2 = mock(SqlSession.class);
        when(targetFactory.openSession())
                .thenReturn(targetSession, targetSession, rollbackSession1, rollbackSession2);
        when(rollbackSession1.delete(anyString(), any())).thenReturn(1);
        when(rollbackSession2.delete(anyString(), any())).thenReturn(1);

        // selectBySagaId for rollback log updates
        ReplicationExecutionLogEntity log1 = ReplicationExecutionLogEntity.builder()
                .executionId(100L).tableName("CUSTOMER").status("SUCCESS").recordCount(1).build();
        ReplicationExecutionLogEntity log2 = ReplicationExecutionLogEntity.builder()
                .executionId(101L).tableName("CONTRACT").status("SUCCESS").recordCount(1).build();
        when(executionLogMapper.selectBySagaId(anyString())).thenReturn(List.of(log1, log2));

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isFalse();
        // 2개 테이블이 ROLLED_BACK 상태
        assertThat(result.getTableDetails()).hasSize(2);
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("ROLLED_BACK");
        assertThat(result.getTableDetails().get(1).getStatus()).isEqualTo("ROLLED_BACK");

        // 역순 롤백: CONTRACT 먼저, 그 다음 CUSTOMER
        var deleteCaptor = ArgumentCaptor.forClass(Map.class);
        verify(rollbackSession1).delete(eq("dynamicDelete"), deleteCaptor.capture());
        assertThat(deleteCaptor.getValue().get("tableName")).isEqualTo("CONTRACT");

        var deleteCaptor2 = ArgumentCaptor.forClass(Map.class);
        verify(rollbackSession2).delete(eq("dynamicDelete"), deleteCaptor2.capture());
        assertThat(deleteCaptor2.getValue().get("tableName")).isEqualTo("CUSTOMER");

        // REPL_EXECUTION_LOG에 ROLLED_BACK 상태 갱신
        verify(executionLogMapper).updateStatus(eq(100L), eq("ROLLED_BACK"), eq(1), eq(null));
        verify(executionLogMapper).updateStatus(eq(101L), eq("ROLLED_BACK"), eq(1), eq(null));
    }

    @Test
    @DisplayName("replicate: 첫 번째 테이블에서 오류 시 롤백 대상이 없다")
    void replicate_firstTableError_noRollbackNeeded() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(sourceSession.selectList(anyString(), any()))
                .thenThrow(new RuntimeException("첫 테이블 오류"));

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getTableDetails()).isEmpty();

        // 롤백용 deleteFromTarget은 호출되지 않아야 함
        verify(executionLogMapper, never()).selectBySagaId(anyString());
    }

    @Test
    @DisplayName("replicate: 롤백 중 추가 오류가 발생해도 나머지 테이블 롤백을 계속한다")
    void replicate_rollbackError_continuesWithRemainingTables() {
        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRule("CONTRACT", 2),
                createRule("CONTRACT_DETAIL", 3)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);

        doReturn(List.of(Map.of("ID", 1)))
                .doReturn(List.of(Map.of("ID", 2)))
                .doThrow(new RuntimeException("3번째 테이블 오류"))
                .when(sourceSession).selectList(anyString(), any());

        // 복제용 세션 2개 + 롤백 시 첫 번째(CONTRACT) 실패, 두 번째(CUSTOMER) 성공
        SqlSession rollbackSession1 = mock(SqlSession.class);
        SqlSession rollbackSession2 = mock(SqlSession.class);
        when(targetFactory.openSession())
                .thenReturn(targetSession, targetSession, rollbackSession1, rollbackSession2);
        when(rollbackSession1.delete(anyString(), any()))
                .thenThrow(new RuntimeException("롤백 실패"));
        when(rollbackSession2.delete(anyString(), any())).thenReturn(1);

        ReplicationExecutionLogEntity log1 = ReplicationExecutionLogEntity.builder()
                .executionId(100L).tableName("CUSTOMER").status("SUCCESS").recordCount(1).build();
        ReplicationExecutionLogEntity log2 = ReplicationExecutionLogEntity.builder()
                .executionId(101L).tableName("CONTRACT").status("SUCCESS").recordCount(1).build();
        when(executionLogMapper.selectBySagaId(anyString())).thenReturn(List.of(log1, log2));

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isFalse();

        // CONTRACT 롤백 실패해도 CUSTOMER 롤백은 시도됨
        verify(rollbackSession1).delete(eq("dynamicDelete"), any());
        verify(rollbackSession2).delete(eq("dynamicDelete"), any());

        // CUSTOMER의 REPL_EXECUTION_LOG는 ROLLED_BACK으로 갱신됨
        verify(executionLogMapper).updateStatus(eq(100L), eq("ROLLED_BACK"), eq(1), eq(null));
    }

    // ── replicate: 비활성 규칙 필터링 ──

    @Test
    @DisplayName("replicate: 비활성 규칙은 복제에서 제외된다")
    void replicate_inactiveRulesExcluded() {
        ReplicationRule activeRule = createRule("CONTRACT", 1);
        ReplicationRule inactiveRule = ReplicationRule.builder()
                .configId(2L).tableName("INACTIVE_TABLE").replicationOrder(2)
                .pkColumns("ID").active(false).build();

        when(replicationConfigService.getReplicationRules("C001"))
                .thenReturn(List.of(activeRule, inactiveRule));
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);
        doReturn(List.of(Map.of("ID", 1))).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
    }

    // ── buildInsertSql ──

    @Test
    @DisplayName("buildInsertSql: 동적 INSERT SQL이 올바르게 생성된다")
    void buildInsertSql_generatesCorrectSql() {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("ID", 1);
        row.put("NAME", "테스트");
        row.put("STATUS", "ACTIVE");

        String sql = engine.buildInsertSql("CONTRACT", row);

        assertThat(sql).startsWith("INSERT INTO CONTRACT (");
        assertThat(sql).contains("ID");
        assertThat(sql).contains("NAME");
        assertThat(sql).contains("STATUS");
        assertThat(sql).contains("VALUES (");
        assertThat(sql).contains("#{row.ID}");
        assertThat(sql).contains("#{row.NAME}");
        assertThat(sql).contains("#{row.STATUS}");
    }

    // ── deleteReplicated: 정상 흐름 ──

    @Test
    @DisplayName("deleteReplicated: 단일 테이블 삭제가 정상 수행된다")
    void deleteReplicated_singleTable_success() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);

        // 활성 업무 참조 없음
        SqlSession refCheckSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        // 삭제 전 백업 데이터 조회용 세션
        SqlSession backupSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession, backupSession);
        List<Map<String, Object>> backupData = List.of(
                Map.of("ID", 1, "NAME", "계약1"),
                Map.of("ID", 2, "NAME", "계약2")
        );
        doReturn(backupData).when(backupSession).selectList(anyString(), any());

        // 삭제 수행용 세션
        SqlSession deleteSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession, backupSession, deleteSession);
        when(deleteSession.delete(eq("dynamicDelete"), any())).thenReturn(2);

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(0).getRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("SUCCESS");
        assertThat(result.getSagaId()).isNotNull();
        assertThat(result.getReferencingBusinesses()).isNull();

        // 실행 이력 기록 확인
        verify(executionLogMapper).insert(any(ReplicationExecutionLogEntity.class));
        verify(executionLogMapper).updateStatus(any(), eq("SUCCESS"), eq(2), eq(null));
    }

    // ── deleteReplicated: 활성 업무 참조 거부 ──

    @Test
    @DisplayName("deleteReplicated: 활성 업무 참조 존재 시 삭제를 거부하고 참조 업무 목록을 반환한다")
    void deleteReplicated_activeBusinessReferences_rejected() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);

        // 활성 업무 참조 존재
        SqlSession refCheckSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession);
        List<Map<String, Object>> references = List.of(
                Map.of("BUSINESS_ID", "BIZ001"),
                Map.of("BUSINESS_ID", "BIZ002")
        );
        doReturn(references).when(refCheckSession).selectList(eq("checkActiveBusinessReferences"), any());

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getTotalRecordCount()).isZero();
        assertThat(result.getErrorMessage()).contains("활성 업무");
        assertThat(result.getReferencingBusinesses()).containsExactly("BIZ001", "BIZ002");

        // 삭제 시도하지 않음
        verify(replicationConfigService, never()).getReplicationRules(anyString());
    }

    // ── deleteReplicated: 역순 삭제 ──

    @Test
    @DisplayName("deleteReplicated: 복수 테이블이 replicationOrder 역순으로 삭제된다")
    void deleteReplicated_multipleTables_deletedInReverseOrder() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRule("CONTRACT", 2),
                createRule("CONTRACT_DETAIL", 3)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);

        // 활성 업무 참조 없음
        SqlSession refCheckSession = mock(SqlSession.class);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        // 백업 + 삭제 세션들
        SqlSession session1 = mock(SqlSession.class);
        SqlSession session2 = mock(SqlSession.class);
        SqlSession session3 = mock(SqlSession.class);
        SqlSession deleteSession1 = mock(SqlSession.class);
        SqlSession deleteSession2 = mock(SqlSession.class);
        SqlSession deleteSession3 = mock(SqlSession.class);

        when(targetFactory.openSession()).thenReturn(
                refCheckSession,
                session1, deleteSession1,   // CONTRACT_DETAIL (order 3, 첫 번째 삭제)
                session2, deleteSession2,   // CONTRACT (order 2, 두 번째 삭제)
                session3, deleteSession3    // CUSTOMER (order 1, 세 번째 삭제)
        );

        doReturn(List.of(Map.of("ID", 1))).when(session1).selectList(anyString(), any());
        doReturn(List.of(Map.of("ID", 2))).when(session2).selectList(anyString(), any());
        doReturn(List.of(Map.of("ID", 3))).when(session3).selectList(anyString(), any());
        when(deleteSession1.delete(anyString(), any())).thenReturn(1);
        when(deleteSession2.delete(anyString(), any())).thenReturn(1);
        when(deleteSession3.delete(anyString(), any())).thenReturn(1);

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(3);
        // 역순: CONTRACT_DETAIL → CONTRACT → CUSTOMER
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT_DETAIL");
        assertThat(result.getTableDetails().get(1).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(2).getTableName()).isEqualTo("CUSTOMER");
    }

    // ── deleteReplicated: 실행 이력 기록 ──

    @Test
    @DisplayName("deleteReplicated: 각 테이블 삭제 시 REPL_EXECUTION_LOG에 DELETE 이력이 기록된다")
    void deleteReplicated_executionLogRecorded() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);

        SqlSession refCheckSession = mock(SqlSession.class);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        SqlSession backupSession = mock(SqlSession.class);
        SqlSession deleteSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession, backupSession, deleteSession);
        doReturn(List.of(Map.of("ID", 1))).when(backupSession).selectList(anyString(), any());
        when(deleteSession.delete(anyString(), any())).thenReturn(1);

        engine.deleteReplicated(deleteRequest);

        ArgumentCaptor<ReplicationExecutionLogEntity> insertCaptor =
                ArgumentCaptor.forClass(ReplicationExecutionLogEntity.class);
        verify(executionLogMapper).insert(insertCaptor.capture());

        ReplicationExecutionLogEntity insertedLog = insertCaptor.getValue();
        assertThat(insertedLog.getOperationType()).isEqualTo("DELETE");
        assertThat(insertedLog.getSourceTenant()).isEqualTo("tenantA");
        assertThat(insertedLog.getTargetTenant()).isEqualTo("tenantB");
        assertThat(insertedLog.getContractId()).isEqualTo("C001");
        assertThat(insertedLog.getTableName()).isEqualTo("CONTRACT");

        verify(executionLogMapper).updateStatus(any(), eq("SUCCESS"), eq(1), eq(null));
    }

    // ── deleteReplicated: 오류 시 롤백 ──

    @Test
    @DisplayName("deleteReplicated: 삭제 중 오류 발생 시 이미 삭제된 데이터를 재삽입하여 롤백한다")
    void deleteReplicated_errorDuringDeletion_rollsBackByReinserting() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);

        // 활성 업무 참조 없음
        SqlSession refCheckSession = mock(SqlSession.class);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        // 첫 번째 테이블(CONTRACT_DETAIL, order 2) 삭제 성공
        SqlSession backupSession1 = mock(SqlSession.class);
        SqlSession deleteSession1 = mock(SqlSession.class);
        List<Map<String, Object>> backupData = new ArrayList<>();
        backupData.add(new HashMap<>(Map.of("ID", 10, "CONTRACT_ID", "C001")));
        doReturn(backupData).when(backupSession1).selectList(anyString(), any());
        when(deleteSession1.delete(anyString(), any())).thenReturn(1);

        // 두 번째 테이블(CONTRACT, order 1) 백업 조회에서 오류
        SqlSession backupSession2 = mock(SqlSession.class);
        when(backupSession2.selectList(anyString(), any()))
                .thenThrow(new RuntimeException("DB 연결 오류"));

        // 롤백용 세션 (CONTRACT_DETAIL 재삽입)
        SqlSession rollbackSession = mock(SqlSession.class);

        when(targetFactory.openSession()).thenReturn(
                refCheckSession,
                backupSession1, deleteSession1,  // CONTRACT_DETAIL 삭제 성공
                backupSession2,                   // CONTRACT 백업 조회 실패
                rollbackSession                   // CONTRACT_DETAIL 롤백 (재삽입)
        );

        // 롤백 시 REPL_EXECUTION_LOG 조회
        ReplicationExecutionLogEntity logEntry = ReplicationExecutionLogEntity.builder()
                .executionId(200L)
                .tableName("CONTRACT_DETAIL")
                .operationType("DELETE")
                .status("SUCCESS")
                .recordCount(1)
                .build();
        when(executionLogMapper.selectBySagaId(anyString())).thenReturn(List.of(logEntry));

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("DB 연결 오류");
        // CONTRACT_DETAIL은 롤백되어 ROLLED_BACK 상태
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT_DETAIL");
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("ROLLED_BACK");

        // 롤백 시 재삽입 확인
        verify(rollbackSession).insert(eq("dynamicInsert"), any());
        verify(rollbackSession).commit();

        // REPL_EXECUTION_LOG에 ROLLED_BACK 상태 갱신 확인
        verify(executionLogMapper).updateStatus(eq(200L), eq("ROLLED_BACK"), eq(1), eq(null));
    }

    @Test
    @DisplayName("deleteReplicated: 규칙이 없으면 빈 결과를 반환한다")
    void deleteReplicated_noRules_returnsEmptyResult() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);

        // 활성 업무 참조 없음
        SqlSession refCheckSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        when(replicationConfigService.getReplicationRules("C001")).thenReturn(List.of());

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isZero();
        assertThat(result.getTableDetails()).isEmpty();
    }

    @Test
    @DisplayName("deleteReplicated: 비활성 규칙은 삭제에서 제외된다")
    void deleteReplicated_inactiveRulesExcluded() {
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();

        ReplicationRule activeRule = createRule("CONTRACT", 1);
        ReplicationRule inactiveRule = ReplicationRule.builder()
                .configId(2L).tableName("INACTIVE_TABLE").replicationOrder(2)
                .pkColumns("ID").active(false).build();

        when(replicationConfigService.getReplicationRules("C001"))
                .thenReturn(List.of(activeRule, inactiveRule));
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);

        SqlSession refCheckSession = mock(SqlSession.class);
        when(refCheckSession.selectList(eq("checkActiveBusinessReferences"), any()))
                .thenReturn(List.of());

        SqlSession backupSession = mock(SqlSession.class);
        SqlSession deleteSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession, backupSession, deleteSession);
        doReturn(List.of(Map.of("ID", 1))).when(backupSession).selectList(anyString(), any());
        when(deleteSession.delete(anyString(), any())).thenReturn(1);

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
    }

    // ── replicate: sagaId 생성 ──

    @Test
    @DisplayName("replicate: 각 복제 요청마다 고유한 sagaId가 생성된다")
    void replicate_generatesUniqueSagaId() {
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(List.of());

        ReplicationResult result1 = engine.replicate(createRequest());
        ReplicationResult result2 = engine.replicate(createRequest());

        assertThat(result1.getSagaId()).isNotEqualTo(result2.getSagaId());
    }

    // ── replicate: 정상 복제 흐름 (Requirements 1.1, 1.2) ──

    @Test
    @DisplayName("replicate: 복수 테이블 복제 시 총 레코드 수가 각 테이블 건수의 합과 일치한다")
    void replicate_multipleTables_totalRecordCountIsSum() {
        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRule("CONTRACT", 2),
                createRule("CONTRACT_DETAIL", 3)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        // 각 테이블마다 다른 건수의 데이터
        doReturn(List.of(Map.of("ID", 1), Map.of("ID", 2)))                          // CUSTOMER: 2건
                .doReturn(List.of(Map.of("ID", 10), Map.of("ID", 11), Map.of("ID", 12))) // CONTRACT: 3건
                .doReturn(List.of(Map.of("ID", 100)))                                     // CONTRACT_DETAIL: 1건
                .when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isEqualTo(6); // 2 + 3 + 1
        assertThat(result.getTableDetails()).hasSize(3);
        assertThat(result.getTableDetails().get(0).getRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails().get(1).getRecordCount()).isEqualTo(3);
        assertThat(result.getTableDetails().get(2).getRecordCount()).isEqualTo(1);
        assertThat(result.getSagaId()).isNotNull();

        // 각 테이블에 대해 실행 이력이 기록됨
        verify(executionLogMapper, times(3)).insert(any(ReplicationExecutionLogEntity.class));
        verify(executionLogMapper, times(3)).updateStatus(any(), eq("SUCCESS"), anyInt(), eq(null));
    }

    @Test
    @DisplayName("replicate: 정상 복제 시 모든 테이블 상태가 SUCCESS이다")
    void replicate_normalFlow_allTableStatusSuccess() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        doReturn(List.of(Map.of("ID", 1))).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getErrorMessage()).isNull();
        for (var detail : result.getTableDetails()) {
            assertThat(detail.getStatus()).isEqualTo("SUCCESS");
        }
    }

    // ── replicate: 빈 데이터 복제 (Requirements 1.1, 1.2) ──

    @Test
    @DisplayName("replicate: 복수 테이블 모두 원본 데이터가 없으면 총 0건으로 성공한다")
    void replicate_allTablesEmpty_successWithZeroTotal() {
        List<ReplicationRule> rules = List.of(
                createRule("CONTRACT", 1),
                createRule("CONTRACT_DETAIL", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);

        when(sourceSession.selectList(anyString(), any())).thenReturn(List.of());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isZero();
        assertThat(result.getTableDetails()).hasSize(2);
        assertThat(result.getTableDetails().get(0).getRecordCount()).isZero();
        assertThat(result.getTableDetails().get(1).getRecordCount()).isZero();

        // 빈 데이터이므로 대상 테넌트 세션은 열리지 않아야 함
        verify(targetFactory, never()).openSession();
    }

    @Test
    @DisplayName("replicate: 일부 테이블만 데이터가 있으면 해당 테이블만 INSERT 수행된다")
    void replicate_mixedEmptyAndNonEmpty_onlyNonEmptyInserted() {
        List<ReplicationRule> rules = List.of(
                createRule("CUSTOMER", 1),
                createRule("CONTRACT", 2)
        );
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        // CUSTOMER: 빈 데이터, CONTRACT: 2건
        doReturn(List.of())
                .doReturn(List.of(Map.of("ID", 1), Map.of("ID", 2)))
                .when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isEqualTo(2);
        assertThat(result.getTableDetails()).hasSize(2);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CUSTOMER");
        assertThat(result.getTableDetails().get(0).getRecordCount()).isZero();
        assertThat(result.getTableDetails().get(1).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(1).getRecordCount()).isEqualTo(2);
    }

    // ── replicate: 단일 테이블 복제 (Requirements 1.1, 1.2) ──

    @Test
    @DisplayName("replicate: 단일 테이블 필터 조건 적용 복제가 정상 수행된다")
    void replicate_singleTableWithFilter_success() {
        List<ReplicationRule> rules = List.of(
                createRuleWithFilter("CONTRACT", 1, "STATUS = 'ACTIVE'"));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> filteredData = List.of(Map.of("ID", 1, "STATUS", "ACTIVE"));
        doReturn(filteredData).when(sourceSession).selectList(anyString(), any());

        ReplicationResult result = engine.replicate(createRequest());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalRecordCount()).isEqualTo(1);
        assertThat(result.getTableDetails()).hasSize(1);
        assertThat(result.getTableDetails().get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(result.getTableDetails().get(0).getRecordCount()).isEqualTo(1);
        assertThat(result.getTableDetails().get(0).getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("replicate: 단일 테이블 복제 시 대상 테넌트에 INSERT가 호출된다")
    void replicate_singleTable_insertsToTarget() {
        List<ReplicationRule> rules = List.of(createRule("CONTRACT", 1));
        when(replicationConfigService.getReplicationRules("C001")).thenReturn(rules);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantA")).thenReturn(sourceFactory);
        when(tenantDataSourceManager.getSqlSessionFactory("tenantB")).thenReturn(targetFactory);
        when(sourceFactory.openSession()).thenReturn(sourceSession);
        when(targetFactory.openSession()).thenReturn(targetSession);

        List<Map<String, Object>> sourceData = List.of(
                Map.of("ID", 1, "NAME", "계약A"),
                Map.of("ID", 2, "NAME", "계약B")
        );
        doReturn(sourceData).when(sourceSession).selectList(anyString(), any());

        engine.replicate(createRequest());

        // 2건의 INSERT 호출 확인
        verify(targetSession, times(2)).insert(eq("dynamicInsert"), any());
        verify(targetSession).commit();
    }
}
