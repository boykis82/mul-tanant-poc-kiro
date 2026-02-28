package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mockito.ArgumentCaptor;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.TableReplicationDetail;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.ReplicationExecutionLogEntity;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Property 7: 오류 시 롤백 보장
 * <p>
 * 임의의 복제 또는 삭제 작업에서 N번째 테이블 처리 중 오류가 발생하면,
 * 1번째부터 N-1번째까지 이미 처리된 데이터가 모두 롤백되어야 한다.
 * </p>
 * <ul>
 *   <li>복제 롤백: 이미 INSERT된 데이터를 DELETE로 제거</li>
 *   <li>삭제 롤백: 이미 DELETE된 데이터를 백업에서 재INSERT</li>
 * </ul>
 * <b>Validates: Requirements 1.6, 2.4</b>
 */
@Tag("Feature: multi-tenant-poc, Property 7: 오류 시 롤백 보장")
class ReplicationEngineRollbackPBTTest {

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
    Arbitrary<String> tableNames() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(15)
                .map(String::toUpperCase);
    }

    @Provide
    Arbitrary<String> pkColumnNames() {
        return Arbitraries.of("ID", "CONTRACT_ID", "SEQ_NO", "PK_COL", "RECORD_ID");
    }

    @Provide
    Arbitrary<Map<String, Object>> dataRow() {
        return Combinators.combine(
                Arbitraries.integers().between(1, 100000),
                Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(30),
                Arbitraries.of("ACTIVE", "INACTIVE", "PENDING", "CLOSED")
        ).as((id, name, status) -> {
            Map<String, Object> row = new HashMap<>();
            row.put("ID", id);
            row.put("NAME", name);
            row.put("STATUS", status);
            return row;
        });
    }

    @Provide
    Arbitrary<List<Map<String, Object>>> nonEmptyDataRows() {
        return dataRow().list().ofMinSize(1).ofMaxSize(5);
    }

    /**
     * Generates a list of rules with unique table names and sequential orders.
     * Minimum 2 tables required so that at least 1 succeeds before the failing one.
     */
    @Provide
    Arbitrary<List<ReplicationRule>> uniqueRuleLists() {
        return Combinators.combine(
                tableNames(),
                pkColumnNames()
        ).as((tableName, pkCol) -> ReplicationRule.builder()
                .configId(1L)
                .tableName(tableName)
                .replicationOrder(1)
                .pkColumns(pkCol)
                .active(true)
                .build())
        .list().ofMinSize(2).ofMaxSize(5)
        .map(rules -> {
            List<ReplicationRule> unique = new ArrayList<>();
            var seenNames = new HashSet<String>();
            int orderCounter = 1;
            for (ReplicationRule rule : rules) {
                String name = rule.getTableName();
                if (seenNames.contains(name)) {
                    name = name + "_" + orderCounter;
                }
                seenNames.add(name);
                unique.add(ReplicationRule.builder()
                        .configId((long) orderCounter)
                        .tableName(name)
                        .replicationOrder(orderCounter)
                        .pkColumns(rule.getPkColumns())
                        .active(true)
                        .build());
                orderCounter++;
            }
            return unique;
        });
    }

    /**
     * Generates a rollback scenario: rules, source data per table, and the index
     * of the table that should fail (failAtIndex is between 1 and rules.size()-1,
     * ensuring at least 1 table succeeds before the failure).
     */
    @Provide
    Arbitrary<RollbackScenario> rollbackScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                uniqueRuleLists(),
                nonEmptyDataRows().list().ofMinSize(2).ofMaxSize(5)
        ).flatAs((source, target, contractId, rules, dataLists) -> {
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            Map<String, List<Map<String, Object>>> tableData = new HashMap<>();
            for (int i = 0; i < rules.size(); i++) {
                List<Map<String, Object>> data = i < dataLists.size() ? dataLists.get(i)
                        : List.of(Map.of("ID", i + 1, "NAME", "DEFAULT", "STATUS", "ACTIVE"));
                tableData.put(rules.get(i).getTableName(), data);
            }
            int maxFailIndex = rules.size() - 1;
            final String finalTarget = target;
            return Arbitraries.integers().between(1, maxFailIndex)
                    .map(failIdx -> new RollbackScenario(
                            source, finalTarget, contractId, rules, tableData, failIdx));
        });
    }

    record RollbackScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules,
            Map<String, List<Map<String, Object>>> sourceDataPerTable,
            int failAtIndex
    ) {}

    // ── Property Tests ──

    /**
     * Property 7 (복제 롤백): 복제 중 N번째 테이블에서 오류 발생 시,
     * 1~N-1번째 테이블에 INSERT된 데이터가 모두 DELETE로 롤백되는지 검증.
     * <p>
     * 검증 방식:
     * - failAtIndex번째 테이블의 source session에서 예외를 발생시킴
     * - 롤백 시 target에서 deleteFromTarget이 호출되는지 확인
     * - 롤백 대상 테이블 수가 failAtIndex(성공한 테이블 수)와 일치하는지 확인
     * - 결과의 tableDetails에서 성공한 테이블들이 ROLLED_BACK 상태인지 확인
     * </p>
     * <b>Validates: Requirements 1.6, 2.4</b>
     */
    @Property(tries = 100)
    void replicateRollbackShouldDeleteAllPreviouslyInsertedData(
            @ForAll("rollbackScenarios") RollbackScenario scenario
    ) {
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory sourceFactory = mock(SqlSessionFactory.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);

        when(configService.getReplicationRules(scenario.contractId())).thenReturn(scenario.rules());
        when(dataSourceManager.getSqlSessionFactory(scenario.sourceTenant())).thenReturn(sourceFactory);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(logMapper.selectBySagaId(anyString())).thenReturn(List.of());

        List<ReplicationRule> sortedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        // Source sessions: succeed for 0..failAtIndex-1, fail at failAtIndex
        List<SqlSession> sourceSessions = new ArrayList<>();
        for (int i = 0; i < sortedRules.size(); i++) {
            SqlSession session = mock(SqlSession.class);
            if (i < scenario.failAtIndex()) {
                List<Map<String, Object>> data = scenario.sourceDataPerTable()
                        .getOrDefault(sortedRules.get(i).getTableName(), List.of());
                doReturn(data).when(session).selectList(anyString(), any());
            } else if (i == scenario.failAtIndex()) {
                doThrow(new RuntimeException("Simulated DB error at table " + sortedRules.get(i).getTableName()))
                        .when(session).selectList(anyString(), any());
            }
            sourceSessions.add(session);
        }
        if (!sourceSessions.isEmpty()) {
            SqlSession first = sourceSessions.get(0);
            SqlSession[] rest = sourceSessions.subList(1, sourceSessions.size()).toArray(new SqlSession[0]);
            when(sourceFactory.openSession()).thenReturn(first, rest);
        }

        // Target sessions: INSERT sessions for successful tables + DELETE sessions for rollback
        List<SqlSession> allTargetSessions = new ArrayList<>();
        int successfulTableCount = scenario.failAtIndex();

        // INSERT sessions for successful tables
        for (int i = 0; i < successfulTableCount; i++) {
            SqlSession session = mock(SqlSession.class);
            allTargetSessions.add(session);
        }

        // DELETE sessions for rollback (one per successfully replicated table)
        List<SqlSession> rollbackSessions = new ArrayList<>();
        for (int i = 0; i < successfulTableCount; i++) {
            SqlSession session = mock(SqlSession.class);
            when(session.delete(anyString(), any())).thenReturn(
                    scenario.sourceDataPerTable()
                            .getOrDefault(sortedRules.get(i).getTableName(), List.of()).size());
            rollbackSessions.add(session);
            allTargetSessions.add(session);
        }

        if (!allTargetSessions.isEmpty()) {
            SqlSession first = allTargetSessions.get(0);
            SqlSession[] rest = allTargetSessions.subList(1, allTargetSessions.size())
                    .toArray(new SqlSession[0]);
            when(targetFactory.openSession()).thenReturn(first, rest);
        }

        // Execute replication
        ReplicationRequest request = ReplicationRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .consentType("BUSINESS_PROCESSING")
                .build();

        ReplicationResult result = engine.replicate(request);

        // 1. Replication should fail
        assertThat(result.isSuccess())
                .as("Replication should fail when table at index %d throws an error", scenario.failAtIndex())
                .isFalse();
        assertThat(result.getErrorMessage()).isNotNull().isNotBlank();

        // 2. Rollback DELETE was called for each successfully replicated table
        int totalRollbackDeletes = 0;
        for (SqlSession rollbackSession : rollbackSessions) {
            try {
                verify(rollbackSession, atLeastOnce()).delete(eq("dynamicDelete"), any());
                totalRollbackDeletes++;
            } catch (AssertionError ignored) {
                // may not have been used
            }
        }
        assertThat(totalRollbackDeletes)
                .as("Rollback should DELETE data from all %d successfully replicated tables",
                        successfulTableCount)
                .isEqualTo(successfulTableCount);

        // 3. Successfully replicated tables have ROLLED_BACK status in tableDetails
        List<TableReplicationDetail> rolledBackDetails = result.getTableDetails().stream()
                .filter(d -> "ROLLED_BACK".equals(d.getStatus()))
                .toList();
        assertThat(rolledBackDetails)
                .as("All %d successfully replicated tables should be marked as ROLLED_BACK",
                        successfulTableCount)
                .hasSize(successfulTableCount);

        // 4. The failing table's log was updated with FAILED status
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(logMapper, atLeast(1)).updateStatus(any(), statusCaptor.capture(), anyInt(), any());
        assertThat(statusCaptor.getAllValues())
                .as("At least one log update should have FAILED status for the failing table")
                .contains("FAILED");
    }

    /**
     * Property 7 (삭제 롤백): 삭제 중 N번째 테이블에서 오류 발생 시,
     * 1~N-1번째 테이블에서 DELETE된 데이터가 백업으로부터 재INSERT되어 롤백되는지 검증.
     * <p>
     * 검증 방식:
     * - 삭제 순서(역순)에서 failAtIndex번째 테이블의 delete session에서 예외를 발생시킴
     * - 롤백 시 target에 백업 데이터가 재INSERT되는지 확인
     * - 결과의 tableDetails에서 성공한 테이블들이 ROLLED_BACK 상태인지 확인
     * </p>
     * <b>Validates: Requirements 1.6, 2.4</b>
     */
    @Property(tries = 100)
    void deleteRollbackShouldReinsertAllPreviouslyDeletedData(
            @ForAll("rollbackScenarios") RollbackScenario scenario
    ) {
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory sourceFactory = mock(SqlSessionFactory.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);

        when(configService.getReplicationRules(scenario.contractId())).thenReturn(scenario.rules());
        when(dataSourceManager.getSqlSessionFactory(scenario.sourceTenant())).thenReturn(sourceFactory);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);
        when(logMapper.selectBySagaId(anyString())).thenReturn(List.of());

        List<ReplicationRule> reversedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        // Target sessions order:
        // 1. Active business check session
        // 2. For each table (reversed order): backup select session + delete session
        // 3. Rollback re-insert sessions (for successfully deleted tables)
        List<SqlSession> allTargetSessions = new ArrayList<>();

        // 1. Active business check session
        SqlSession checkSession = mock(SqlSession.class);
        doReturn(List.of()).when(checkSession).selectList(anyString(), any());
        allTargetSessions.add(checkSession);

        List<String> successfullyDeletedTables = new ArrayList<>();
        Map<String, List<Map<String, Object>>> backupDataPerTable = new HashMap<>();

        // 2. For each table: backup select + delete
        for (int i = 0; i < reversedRules.size(); i++) {
            ReplicationRule rule = reversedRules.get(i);
            List<Map<String, Object>> tableData = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());

            if (i < scenario.failAtIndex()) {
                // Backup select session
                SqlSession selectSession = mock(SqlSession.class);
                doReturn(tableData).when(selectSession).selectList(anyString(), any());
                allTargetSessions.add(selectSession);

                // Delete session - succeeds
                SqlSession deleteSession = mock(SqlSession.class);
                when(deleteSession.delete(anyString(), any())).thenReturn(tableData.size());
                allTargetSessions.add(deleteSession);

                successfullyDeletedTables.add(rule.getTableName());
                backupDataPerTable.put(rule.getTableName(), tableData);
            } else if (i == scenario.failAtIndex()) {
                // Backup select session (still consumed before delete attempt)
                SqlSession selectSession = mock(SqlSession.class);
                doReturn(tableData).when(selectSession).selectList(anyString(), any());
                allTargetSessions.add(selectSession);

                // Delete session - fails
                SqlSession deleteSession = mock(SqlSession.class);
                when(deleteSession.delete(anyString(), any()))
                        .thenThrow(new RuntimeException("Simulated delete error at " + rule.getTableName()));
                allTargetSessions.add(deleteSession);
            }
            // Tables after failAtIndex won't be reached
        }

        // 3. Rollback re-insert sessions
        // rollbackDeletedData reverses deletedBackups and re-inserts (parent tables first)
        List<SqlSession> rollbackInsertSessions = new ArrayList<>();
        for (int i = successfullyDeletedTables.size() - 1; i >= 0; i--) {
            String tableName = successfullyDeletedTables.get(i);
            List<Map<String, Object>> data = backupDataPerTable.getOrDefault(tableName, List.of());
            if (!data.isEmpty()) {
                SqlSession insertSession = mock(SqlSession.class);
                rollbackInsertSessions.add(insertSession);
                allTargetSessions.add(insertSession);
            }
        }

        if (!allTargetSessions.isEmpty()) {
            SqlSession first = allTargetSessions.get(0);
            SqlSession[] rest = allTargetSessions.subList(1, allTargetSessions.size())
                    .toArray(new SqlSession[0]);
            when(targetFactory.openSession()).thenReturn(first, rest);
        }

        // Execute deletion
        ReplicationDeleteRequest request = ReplicationDeleteRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .build();

        ReplicationResult result = engine.deleteReplicated(request);

        // 1. Deletion should fail
        assertThat(result.isSuccess())
                .as("Deletion should fail when table at index %d throws an error", scenario.failAtIndex())
                .isFalse();
        assertThat(result.getErrorMessage()).isNotNull().isNotBlank();

        // 2. Rollback re-INSERT was called for each successfully deleted table with data
        int reinsertSessionsUsed = 0;
        for (SqlSession insertSession : rollbackInsertSessions) {
            try {
                verify(insertSession, atLeastOnce()).insert(eq("dynamicInsert"), any());
                verify(insertSession).commit();
                reinsertSessionsUsed++;
            } catch (AssertionError ignored) {
                // Session may not have been used
            }
        }

        int tablesWithData = 0;
        for (String tableName : successfullyDeletedTables) {
            if (!backupDataPerTable.getOrDefault(tableName, List.of()).isEmpty()) {
                tablesWithData++;
            }
        }
        assertThat(reinsertSessionsUsed)
                .as("Rollback should re-INSERT data for all %d successfully deleted tables with data",
                        tablesWithData)
                .isEqualTo(tablesWithData);

        // 3. Successfully deleted tables have ROLLED_BACK status in tableDetails
        List<TableReplicationDetail> rolledBackDetails = result.getTableDetails().stream()
                .filter(d -> "ROLLED_BACK".equals(d.getStatus()))
                .toList();
        assertThat(rolledBackDetails)
                .as("All %d successfully deleted tables should be marked as ROLLED_BACK",
                        successfullyDeletedTables.size())
                .hasSize(successfullyDeletedTables.size());

        // 4. The failing table's log was updated with FAILED status
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(logMapper, atLeast(1)).updateStatus(any(), statusCaptor.capture(), anyInt(), any());
        assertThat(statusCaptor.getAllValues())
                .as("At least one log update should have FAILED status for the failing table")
                .contains("FAILED");
    }
}
