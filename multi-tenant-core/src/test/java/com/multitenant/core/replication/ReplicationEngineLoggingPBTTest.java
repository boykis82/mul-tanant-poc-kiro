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
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.entity.ReplicationExecutionLogEntity;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 6: 작업 결과 로깅 완전성
 * <p>
 * 임의의 복제/삭제/크로스테넌트 트랜잭션 작업 후 로그에 성공/실패 상태,
 * 처리 건수, 대상 테이블 목록이 포함되는지 검증한다.
 * </p>
 * <p>
 * 검증 방식: ReplicationEngine의 replicate() 및 deleteReplicated() 호출 후,
 * executionLogMapper에 기록된 ReplicationExecutionLogEntity가 status, recordCount,
 * tableName 필드를 모두 포함하는지 확인한다.
 * </p>
 * <b>Validates: Requirements 1.5, 2.3, 3.5</b>
 */
@Tag("Feature: multi-tenant-poc, Property 6: 작업 결과 로깅 완전성")
class ReplicationEngineLoggingPBTTest {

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
    Arbitrary<List<Map<String, Object>>> dataRows() {
        return dataRow().list().ofMinSize(0).ofMaxSize(10);
    }

    /**
     * Generates a list of rules with unique table names and unique orders.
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
        .list().ofMinSize(1).ofMaxSize(5)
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
     * Generates a logging scenario with rules and corresponding source data per table.
     */
    @Provide
    Arbitrary<LoggingScenario> loggingScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                uniqueRuleLists(),
                dataRows().list().ofMinSize(1).ofMaxSize(5)
        ).as((source, target, contractId, rules, dataLists) -> {
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            Map<String, List<Map<String, Object>>> tableData = new HashMap<>();
            for (int i = 0; i < rules.size(); i++) {
                List<Map<String, Object>> data = i < dataLists.size() ? dataLists.get(i) : List.of();
                tableData.put(rules.get(i).getTableName(), data);
            }
            return new LoggingScenario(source, target, contractId, rules, tableData);
        });
    }

    record LoggingScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules,
            Map<String, List<Map<String, Object>>> sourceDataPerTable
    ) {}

    // ── Helper: setup mocks for ReplicationEngine ──

    private record EngineTestContext(
            ReplicationEngine engine,
            ReplicationExecutionLogMapper logMapper,
            SqlSessionFactory sourceFactory,
            SqlSessionFactory targetFactory
    ) {}

    private EngineTestContext setupEngine(LoggingScenario scenario) {
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory sourceFactory = mock(SqlSessionFactory.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);

        when(configService.getReplicationRules(scenario.contractId())).thenReturn(scenario.rules());
        when(dataSourceManager.getSqlSessionFactory(scenario.sourceTenant())).thenReturn(sourceFactory);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);

        List<ReplicationRule> sortedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        // Setup source sessions
        List<SqlSession> sourceSessions = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            SqlSession session = mock(SqlSession.class);
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            doReturn(data).when(session).selectList(anyString(), any());
            sourceSessions.add(session);
        }
        if (!sourceSessions.isEmpty()) {
            SqlSession first = sourceSessions.get(0);
            SqlSession[] rest = sourceSessions.subList(1, sourceSessions.size()).toArray(new SqlSession[0]);
            when(sourceFactory.openSession()).thenReturn(first, rest);
        }

        // Setup target sessions
        List<SqlSession> targetSessionsWithData = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            if (!data.isEmpty()) {
                SqlSession session = mock(SqlSession.class);
                targetSessionsWithData.add(session);
            }
        }
        if (!targetSessionsWithData.isEmpty()) {
            SqlSession first = targetSessionsWithData.get(0);
            SqlSession[] rest = targetSessionsWithData.subList(1, targetSessionsWithData.size())
                    .toArray(new SqlSession[0]);
            when(targetFactory.openSession()).thenReturn(first, rest);
        }

        return new EngineTestContext(engine, logMapper, sourceFactory, targetFactory);
    }

    private EngineTestContext setupEngineForDelete(LoggingScenario scenario) {
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory sourceFactory = mock(SqlSessionFactory.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);

        when(configService.getReplicationRules(scenario.contractId())).thenReturn(scenario.rules());
        when(dataSourceManager.getSqlSessionFactory(scenario.sourceTenant())).thenReturn(sourceFactory);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);

        List<ReplicationRule> reversedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        // Setup target sessions for delete: first for active business check, then for each table
        // Active business check session
        SqlSession checkSession = mock(SqlSession.class);
        doReturn(List.of()).when(checkSession).selectList(anyString(), any());

        // For each table: backup select session + delete session
        List<SqlSession> allTargetSessions = new ArrayList<>();
        allTargetSessions.add(checkSession); // first openSession for active business check

        for (ReplicationRule rule : reversedRules) {
            // Backup select session
            SqlSession selectSession = mock(SqlSession.class);
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            doReturn(data).when(selectSession).selectList(anyString(), any());
            allTargetSessions.add(selectSession);

            // Delete session
            SqlSession deleteSession = mock(SqlSession.class);
            when(deleteSession.delete(anyString(), any())).thenReturn(data.size());
            allTargetSessions.add(deleteSession);
        }

        if (!allTargetSessions.isEmpty()) {
            SqlSession first = allTargetSessions.get(0);
            SqlSession[] rest = allTargetSessions.subList(1, allTargetSessions.size())
                    .toArray(new SqlSession[0]);
            when(targetFactory.openSession()).thenReturn(first, rest);
        }

        return new EngineTestContext(engine, logMapper, sourceFactory, targetFactory);
    }

    // ── Property Tests ──

    /**
     * Property 6 (복제): 복제 작업 후 로그에 성공/실패 상태, 처리 건수, 대상 테이블명이 포함되는지 검증.
     * <p>
     * 각 테이블에 대해 executionLogMapper.insert()로 초기 로그가 기록되고,
     * executionLogMapper.updateStatus()로 최종 상태(SUCCESS), 처리 건수가 갱신되는지 확인한다.
     * </p>
     * <b>Validates: Requirements 1.5, 2.3, 3.5</b>
     */
    @Property(tries = 100)
    void replicateOperationShouldLogStatusRecordCountAndTableName(
            @ForAll("loggingScenarios") LoggingScenario scenario
    ) {
        EngineTestContext ctx = setupEngine(scenario);

        ReplicationRequest request = ReplicationRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .consentType("BUSINESS_PROCESSING")
                .build();

        ReplicationResult result = ctx.engine().replicate(request);

        // Verify replication succeeded
        assertThat(result.isSuccess()).isTrue();

        List<ReplicationRule> sortedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        // Capture all insert calls to executionLogMapper
        ArgumentCaptor<ReplicationExecutionLogEntity> insertCaptor =
                ArgumentCaptor.forClass(ReplicationExecutionLogEntity.class);
        verify(ctx.logMapper(), times(sortedRules.size())).insert(insertCaptor.capture());

        List<ReplicationExecutionLogEntity> insertedLogs = insertCaptor.getAllValues();

        // Verify: each table has a log entry with required fields
        for (int i = 0; i < sortedRules.size(); i++) {
            ReplicationRule rule = sortedRules.get(i);
            ReplicationExecutionLogEntity logEntry = insertedLogs.get(i);

            // 1. Status is present (initial status is IN_PROGRESS)
            assertThat(logEntry.getStatus())
                    .as("Log entry for table '%s' should have a status", rule.getTableName())
                    .isNotNull()
                    .isNotBlank();

            // 2. Table name is present and matches
            assertThat(logEntry.getTableName())
                    .as("Log entry should contain the target table name")
                    .isEqualTo(rule.getTableName());

            // 3. Operation type is REPLICATE
            assertThat(logEntry.getOperationType())
                    .as("Log entry should have operation type REPLICATE")
                    .isEqualTo("REPLICATE");

            // 4. Saga ID is present
            assertThat(logEntry.getSagaId())
                    .as("Log entry should have a saga ID")
                    .isNotNull()
                    .isNotBlank();

            // 5. Source/target tenant recorded
            assertThat(logEntry.getSourceTenant()).isEqualTo(scenario.sourceTenant());
            assertThat(logEntry.getTargetTenant()).isEqualTo(scenario.targetTenant());
        }

        // Verify: updateStatus was called for each table with SUCCESS and correct record count
        int expectedDataSize = sortedRules.stream()
                .mapToInt(rule -> scenario.sourceDataPerTable()
                        .getOrDefault(rule.getTableName(), List.of()).size())
                .sum();

        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> countCaptor = ArgumentCaptor.forClass(Integer.class);

        verify(ctx.logMapper(), times(sortedRules.size())).updateStatus(
                idCaptor.capture(), statusCaptor.capture(), countCaptor.capture(), any());

        // All final statuses should be SUCCESS
        for (String status : statusCaptor.getAllValues()) {
            assertThat(status)
                    .as("Final log status should be SUCCESS for successful replication")
                    .isEqualTo("SUCCESS");
        }

        // Record counts should match source data sizes
        List<Integer> capturedCounts = countCaptor.getAllValues();
        for (int i = 0; i < sortedRules.size(); i++) {
            ReplicationRule rule = sortedRules.get(i);
            int expectedCount = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of()).size();
            assertThat(capturedCounts.get(i))
                    .as("Record count for table '%s' should be %d", rule.getTableName(), expectedCount)
                    .isEqualTo(expectedCount);
        }
    }

    /**
     * Property 6 (삭제): 삭제 작업 후 로그에 성공/실패 상태, 처리 건수, 대상 테이블명이 포함되는지 검증.
     * <b>Validates: Requirements 1.5, 2.3, 3.5</b>
     */
    @Property(tries = 100)
    void deleteOperationShouldLogStatusRecordCountAndTableName(
            @ForAll("loggingScenarios") LoggingScenario scenario
    ) {
        EngineTestContext ctx = setupEngineForDelete(scenario);

        ReplicationDeleteRequest request = ReplicationDeleteRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .build();

        ReplicationResult result = ctx.engine().deleteReplicated(request);

        // Verify deletion succeeded
        assertThat(result.isSuccess()).isTrue();

        List<ReplicationRule> reversedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        // Capture all insert calls to executionLogMapper
        ArgumentCaptor<ReplicationExecutionLogEntity> insertCaptor =
                ArgumentCaptor.forClass(ReplicationExecutionLogEntity.class);
        verify(ctx.logMapper(), times(reversedRules.size())).insert(insertCaptor.capture());

        List<ReplicationExecutionLogEntity> insertedLogs = insertCaptor.getAllValues();

        // Verify: each table has a log entry with required fields
        for (int i = 0; i < reversedRules.size(); i++) {
            ReplicationRule rule = reversedRules.get(i);
            ReplicationExecutionLogEntity logEntry = insertedLogs.get(i);

            // 1. Status is present
            assertThat(logEntry.getStatus())
                    .as("Log entry for table '%s' should have a status", rule.getTableName())
                    .isNotNull()
                    .isNotBlank();

            // 2. Table name is present and matches
            assertThat(logEntry.getTableName())
                    .as("Log entry should contain the target table name")
                    .isEqualTo(rule.getTableName());

            // 3. Operation type is DELETE
            assertThat(logEntry.getOperationType())
                    .as("Log entry should have operation type DELETE")
                    .isEqualTo("DELETE");

            // 4. Saga ID is present
            assertThat(logEntry.getSagaId())
                    .as("Log entry should have a saga ID")
                    .isNotNull()
                    .isNotBlank();

            // 5. Source/target tenant recorded
            assertThat(logEntry.getSourceTenant()).isEqualTo(scenario.sourceTenant());
            assertThat(logEntry.getTargetTenant()).isEqualTo(scenario.targetTenant());
        }

        // Verify: updateStatus was called for each table with SUCCESS and correct record count
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> countCaptor = ArgumentCaptor.forClass(Integer.class);

        verify(ctx.logMapper(), times(reversedRules.size())).updateStatus(
                any(), statusCaptor.capture(), countCaptor.capture(), any());

        // All final statuses should be SUCCESS
        for (String status : statusCaptor.getAllValues()) {
            assertThat(status)
                    .as("Final log status should be SUCCESS for successful deletion")
                    .isEqualTo("SUCCESS");
        }

        // Record counts should match data sizes
        List<Integer> capturedCounts = countCaptor.getAllValues();
        for (int i = 0; i < reversedRules.size(); i++) {
            ReplicationRule rule = reversedRules.get(i);
            int expectedCount = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of()).size();
            assertThat(capturedCounts.get(i))
                    .as("Record count for table '%s' should be %d", rule.getTableName(), expectedCount)
                    .isEqualTo(expectedCount);
        }
    }

    /**
     * Property 6 (복제 실패): 복제 중 오류 발생 시에도 로그에 FAILED 상태가 기록되는지 검증.
     * <b>Validates: Requirements 1.5, 2.3, 3.5</b>
     */
    @Property(tries = 100)
    void failedReplicateOperationShouldLogFailedStatus(
            @ForAll("loggingScenarios") LoggingScenario scenario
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

        List<ReplicationRule> sortedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        // Make the first table's source session throw an exception
        SqlSession failingSourceSession = mock(SqlSession.class);
        doThrow(new RuntimeException("DB connection error"))
                .when(failingSourceSession).selectList(anyString(), any());
        when(sourceFactory.openSession()).thenReturn(failingSourceSession);

        // Setup rollback target session (for rollback of already-replicated data)
        SqlSession rollbackSession = mock(SqlSession.class);
        when(rollbackSession.delete(anyString(), any())).thenReturn(0);
        when(targetFactory.openSession()).thenReturn(rollbackSession);

        // Also mock selectBySagaId for rollback
        when(logMapper.selectBySagaId(anyString())).thenReturn(List.of());

        ReplicationRequest request = ReplicationRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .consentType("BUSINESS_PROCESSING")
                .build();

        ReplicationResult result = engine.replicate(request);

        // Verify replication failed
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).isNotNull();

        // Verify: at least one log entry was inserted (for the first table that failed)
        ArgumentCaptor<ReplicationExecutionLogEntity> insertCaptor =
                ArgumentCaptor.forClass(ReplicationExecutionLogEntity.class);
        verify(logMapper, atLeastOnce()).insert(insertCaptor.capture());

        ReplicationExecutionLogEntity firstLog = insertCaptor.getValue();
        assertThat(firstLog.getTableName())
                .as("Failed log entry should have a table name")
                .isNotNull()
                .isNotBlank();
        assertThat(firstLog.getOperationType()).isEqualTo("REPLICATE");

        // Verify: updateStatus was called with FAILED status
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(logMapper, atLeastOnce()).updateStatus(any(), statusCaptor.capture(), any(int.class), any());

        assertThat(statusCaptor.getAllValues())
                .as("At least one log update should have FAILED status")
                .contains("FAILED");
    }
}
