package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mockito.ArgumentCaptor;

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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 1: 복제 데이터 동등성
 * <p>
 * 임의의 계약 데이터와 테넌트 쌍에 대해, 복제 실행 후 대상 테넌트의 복제 데이터는
 * 원본 테넌트의 원본 데이터와 동일해야 한다 (Replication Config에 정의된 모든 테이블에 대해).
 * </p>
 * <p>
 * 검증 방식: ReplicationEngine.replicate()를 호출한 후, 대상 테넌트에 INSERT된 데이터가
 * 원본 테넌트에서 SELECT한 데이터와 정확히 동일한지 확인한다.
 * </p>
 * <b>Validates: Requirements 1.1, 1.2</b>
 */
@Tag("Feature: multi-tenant-poc, Property 1: 복제 데이터 동등성")
class ReplicationEngineDataEqualityPBTTest {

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

    @Provide
    Arbitrary<ReplicationRule> activeRules() {
        return Combinators.combine(
                tableNames(),
                Arbitraries.integers().between(1, 500),
                pkColumnNames()
        ).as((tableName, order, pkCol) -> ReplicationRule.builder()
                .configId((long) order)
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns(pkCol)
                .active(true)
                .build());
    }

    /**
     * Generates a list of rules with unique table names and unique orders.
     */
    @Provide
    Arbitrary<List<ReplicationRule>> uniqueRuleLists() {
        return activeRules().list().ofMinSize(1).ofMaxSize(5)
                .map(rules -> {
                    // Deduplicate by table name and order
                    List<ReplicationRule> unique = new ArrayList<>();
                    var seenNames = new java.util.HashSet<String>();
                    var seenOrders = new java.util.HashSet<Integer>();
                    int orderCounter = 1;
                    for (ReplicationRule rule : rules) {
                        String name = rule.getTableName();
                        if (seenNames.contains(name)) {
                            name = name + "_" + orderCounter;
                        }
                        seenNames.add(name);
                        while (seenOrders.contains(orderCounter)) {
                            orderCounter++;
                        }
                        seenOrders.add(orderCounter);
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
     * Generates a scenario with rules and corresponding source data per table.
     */
    @Provide
    Arbitrary<ReplicationScenario> replicationScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                uniqueRuleLists(),
                dataRows().list().ofMinSize(1).ofMaxSize(5)
        ).as((source, target, contractId, rules, dataLists) -> {
            // Ensure source != target
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            // Map each rule to its source data
            Map<String, List<Map<String, Object>>> tableData = new HashMap<>();
            for (int i = 0; i < rules.size(); i++) {
                List<Map<String, Object>> data = i < dataLists.size() ? dataLists.get(i) : List.of();
                tableData.put(rules.get(i).getTableName(), data);
            }
            return new ReplicationScenario(source, target, contractId, rules, tableData);
        });
    }

    record ReplicationScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules,
            Map<String, List<Map<String, Object>>> sourceDataPerTable
    ) {}

    // ── Property Tests ──

    /**
     * Property 1: 복제 데이터 동등성
     * <p>
     * 임의의 계약 데이터와 테넌트 쌍에 대해 복제 후 대상 테넌트에 INSERT된 데이터가
     * 원본 테넌트에서 SELECT한 데이터와 정확히 동일한지 검증한다.
     * </p>
     * <b>Validates: Requirements 1.1, 1.2</b>
     */
    @Property(tries = 100)
    void replicatedDataShouldBeIdenticalToSourceData(
            @ForAll("replicationScenarios") ReplicationScenario scenario
    ) {
        // Setup mocks
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory sourceFactory = mock(SqlSessionFactory.class);
        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);

        when(configService.getReplicationRules(scenario.contractId())).thenReturn(scenario.rules());
        when(dataSourceManager.getSqlSessionFactory(scenario.sourceTenant())).thenReturn(sourceFactory);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);

        // Sort rules by replicationOrder (same as engine does)
        List<ReplicationRule> sortedRules = scenario.rules().stream()
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .toList();

        // Setup source sessions: each table gets its own session returning its data
        List<SqlSession> sourceSessions = new ArrayList<>();
        for (ReplicationRule rule : sortedRules) {
            SqlSession session = mock(SqlSession.class);
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());
            doReturn(data).when(session).selectList(anyString(), any());
            sourceSessions.add(session);
        }

        // Chain source factory openSession calls
        if (!sourceSessions.isEmpty()) {
            SqlSession first = sourceSessions.get(0);
            SqlSession[] rest = sourceSessions.subList(1, sourceSessions.size()).toArray(new SqlSession[0]);
            when(sourceFactory.openSession()).thenReturn(first, rest);
        }

        // Setup target sessions: capture all inserts
        List<SqlSession> targetSessions = new ArrayList<>();
        for (int i = 0; i < sortedRules.size(); i++) {
            SqlSession session = mock(SqlSession.class);
            targetSessions.add(session);
        }

        // Only create target sessions for tables that have data
        List<SqlSession> targetSessionsWithData = new ArrayList<>();
        for (int i = 0; i < sortedRules.size(); i++) {
            List<Map<String, Object>> data = scenario.sourceDataPerTable()
                    .getOrDefault(sortedRules.get(i).getTableName(), List.of());
            if (!data.isEmpty()) {
                targetSessionsWithData.add(targetSessions.get(i));
            }
        }

        if (!targetSessionsWithData.isEmpty()) {
            SqlSession first = targetSessionsWithData.get(0);
            SqlSession[] rest = targetSessionsWithData.subList(1, targetSessionsWithData.size())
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

        // Verify: replication succeeded
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTableDetails()).hasSize(sortedRules.size());

        // Verify: for each table, the data inserted into target equals the source data
        int totalExpectedRecords = 0;
        for (int i = 0; i < sortedRules.size(); i++) {
            ReplicationRule rule = sortedRules.get(i);
            List<Map<String, Object>> expectedData = scenario.sourceDataPerTable()
                    .getOrDefault(rule.getTableName(), List.of());

            TableReplicationDetail detail = result.getTableDetails().get(i);
            assertThat(detail.getTableName()).isEqualTo(rule.getTableName());
            assertThat(detail.getRecordCount()).isEqualTo(expectedData.size());
            assertThat(detail.getStatus()).isEqualTo("SUCCESS");

            // Verify each row was inserted into the target with the exact same data
            if (!expectedData.isEmpty()) {
                SqlSession targetSession = targetSessions.get(i);
                ArgumentCaptor<Map> insertCaptor = ArgumentCaptor.forClass(Map.class);
                verify(targetSession, times(expectedData.size()))
                        .insert(eq("dynamicInsert"), insertCaptor.capture());

                List<Map> capturedInserts = insertCaptor.getAllValues();
                for (int j = 0; j < expectedData.size(); j++) {
                    Map<String, Object> capturedParams = capturedInserts.get(j);
                    // The insert call passes Map.of("tableName", ..., "row", row)
                    assertThat(capturedParams).containsKey("tableName");
                    assertThat(capturedParams.get("tableName")).isEqualTo(rule.getTableName());
                    assertThat(capturedParams).containsKey("row");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> insertedRow = (Map<String, Object>) capturedParams.get("row");
                    assertThat(insertedRow).isEqualTo(expectedData.get(j));
                }

                verify(targetSession).commit();
            }

            totalExpectedRecords += expectedData.size();
        }

        // Verify total record count
        assertThat(result.getTotalRecordCount()).isEqualTo(totalExpectedRecords);
    }
}
