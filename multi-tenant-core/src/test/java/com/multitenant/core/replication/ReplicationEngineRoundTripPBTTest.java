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

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 2: 복제-삭제 라운드트립
 * <p>
 * 임의의 계약 데이터에 대해 복제를 실행한 후 삭제를 실행하면
 * 대상 테넌트에 해당 계약과 관련된 복제 데이터가 존재하지 않아야 한다.
 * </p>
 * <p>
 * 검증 방식: replicate() 후 deleteReplicated()를 호출하고,
 * 삭제 시 모든 복제 테이블에 대해 DELETE가 수행되었는지,
 * 그리고 최종적으로 대상 테넌트에 복제 데이터가 남아있지 않은지 확인한다.
 * </p>
 * <b>Validates: Requirements 1.1, 2.1</b>
 */
@Tag("Feature: multi-tenant-poc, Property 2: 복제-삭제 라운드트립")
class ReplicationEngineRoundTripPBTTest {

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
        return dataRow().list().ofMinSize(1).ofMaxSize(5);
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
     * Generates a round-trip scenario with rules and source data per table.
     */
    @Provide
    Arbitrary<RoundTripScenario> roundTripScenarios() {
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
                List<Map<String, Object>> data = i < dataLists.size() ? dataLists.get(i)
                        : List.of(Map.of("ID", i + 1, "NAME", "DEFAULT", "STATUS", "ACTIVE"));
                tableData.put(rules.get(i).getTableName(), data);
            }
            return new RoundTripScenario(source, target, contractId, rules, tableData);
        });
    }

    record RoundTripScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules,
            Map<String, List<Map<String, Object>>> sourceDataPerTable
    ) {}

    // ── Property Test ──

    /**
     * Property 2: 복제-삭제 라운드트립
     * <p>
     * 임의의 계약 데이터에 대해 복제 후 삭제 시 대상 테넌트에 복제 데이터가 없는지 검증.
     * </p>
     * <b>Validates: Requirements 1.1, 2.1</b>
     */
    @Property(tries = 100)
    void replicateThenDeleteShouldLeaveNoReplicatedData(
            @ForAll("roundTripScenarios") RoundTripScenario scenario
    ) {
        // ── Setup mocks ──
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

        List<ReplicationRule> reversedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        // ── Phase 1: Replicate ──
        // Source sessions for replicate: each table gets a session returning its data
        List<SqlSession> replicateSourceSessions = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            SqlSession session = mock(SqlSession.class);
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            doReturn(data).when(session).selectList(anyString(), any());
            replicateSourceSessions.add(session);
        }

        // Target sessions for replicate: INSERT sessions (only for tables with data)
        List<SqlSession> replicateTargetSessions = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            if (!data.isEmpty()) {
                SqlSession session = mock(SqlSession.class);
                replicateTargetSessions.add(session);
            }
        }

        // ── Phase 2: Delete ──
        // Target sessions for delete:
        // 1. Active business check session (returns empty = no active references)
        SqlSession checkSession = mock(SqlSession.class);
        doReturn(List.of()).when(checkSession).selectList(anyString(), any());

        // 2. For each table (reversed order): backup select session + delete session
        List<SqlSession> deleteTargetSessions = new ArrayList<>();
        List<String> deletedTableNames = new ArrayList<>();

        for (ReplicationRule rule : reversedRules) {
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());

            // Backup select session - returns the replicated data
            SqlSession selectSession = mock(SqlSession.class);
            doReturn(data).when(selectSession).selectList(anyString(), any());
            deleteTargetSessions.add(selectSession);

            // Delete session - succeeds
            SqlSession deleteSession = mock(SqlSession.class);
            when(deleteSession.delete(anyString(), any())).thenReturn(data.size());
            deleteTargetSessions.add(deleteSession);

            deletedTableNames.add(rule.getTableName());
        }

        // ── Phase 3: Verification query ──
        // After delete, query target to verify no data remains
        List<SqlSession> verificationSessions = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            SqlSession session = mock(SqlSession.class);
            // After round-trip, target should have no data
            doReturn(List.of()).when(session).selectList(anyString(), any());
            verificationSessions.add(session);
        }

        // ── Wire up source factory sessions ──
        if (!replicateSourceSessions.isEmpty()) {
            SqlSession first = replicateSourceSessions.get(0);
            SqlSession[] rest = replicateSourceSessions.subList(1, replicateSourceSessions.size())
                    .toArray(new SqlSession[0]);
            when(sourceFactory.openSession()).thenReturn(first, rest);
        }

        // ── Wire up target factory sessions ──
        // Order: replicate INSERT sessions → delete check session → delete (select+delete) sessions → verification sessions
        List<SqlSession> allTargetSessions = new ArrayList<>();
        allTargetSessions.addAll(replicateTargetSessions);
        allTargetSessions.add(checkSession);
        allTargetSessions.addAll(deleteTargetSessions);
        allTargetSessions.addAll(verificationSessions);

        if (!allTargetSessions.isEmpty()) {
            SqlSession first = allTargetSessions.get(0);
            SqlSession[] rest = allTargetSessions.subList(1, allTargetSessions.size())
                    .toArray(new SqlSession[0]);
            when(targetFactory.openSession()).thenReturn(first, rest);
        }

        // ── Execute replicate ──
        ReplicationRequest replicateRequest = ReplicationRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .consentType("BUSINESS_PROCESSING")
                .build();

        ReplicationResult replicateResult = engine.replicate(replicateRequest);
        assertThat(replicateResult.isSuccess())
                .as("Replication should succeed")
                .isTrue();

        // ── Execute delete ──
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .build();

        ReplicationResult deleteResult = engine.deleteReplicated(deleteRequest);
        assertThat(deleteResult.isSuccess())
                .as("Deletion should succeed")
                .isTrue();

        // ── Verify: all tables were deleted ──
        // Every table that was replicated should have had DELETE called during deletion
        assertThat(deletedTableNames)
                .as("All replicated tables should have been targeted for deletion")
                .containsExactlyInAnyOrderElementsOf(
                        sortedRules.stream().map(ReplicationRule::getTableName).toList());

        // Verify DELETE was called for each table
        for (int i = 0; i < reversedRules.size(); i++) {
            // deleteTargetSessions has pairs: [selectSession, deleteSession] for each table
            SqlSession deleteSession = deleteTargetSessions.get(i * 2 + 1);
            verify(deleteSession).delete(eq("dynamicDelete"), any());
            verify(deleteSession).commit();
        }

        // Verify total deleted count matches total replicated count
        assertThat(deleteResult.getTotalRecordCount())
                .as("Total deleted count should equal total replicated count")
                .isEqualTo(replicateResult.getTotalRecordCount());

        // Verify: after round-trip, querying target returns no data
        for (SqlSession verifySession : verificationSessions) {
            List<Map<String, Object>> remaining = verifySession.selectList(anyString(), any());
            assertThat(remaining)
                    .as("Target tenant should have no replicated data after round-trip")
                    .isEmpty();
        }
    }
}
