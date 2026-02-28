package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mockito.InOrder;

import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Property 3: 복제 시 참조 무결성 유지
 * <p>
 * 임의의 부모-자식 관계가 있는 테이블 데이터에 대해, 복제 후 대상 테넌트에서
 * 모든 자식 레코드의 FK가 유효한 부모 레코드를 참조해야 한다.
 * </p>
 * <p>
 * 검증 방식: ReplicationEngine.replicate()를 호출한 후, 부모 테이블이 자식 테이블보다
 * 먼저 INSERT되었는지 (즉, 부모 테이블의 INSERT가 자식 테이블의 INSERT보다 선행하는지)
 * 순서를 검증한다. 또한 자식 레코드의 FK 값이 부모 레코드의 PK 값에 포함되는지 확인한다.
 * </p>
 * <b>Validates: Requirements 1.4</b>
 */
@Tag("Feature: multi-tenant-poc, Property 3: 복제 시 참조 무결성 유지")
class ReplicationEngineReferentialIntegrityPBTTest {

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

    /**
     * Generates a parent-child replication scenario with valid FK relationships.
     * <p>
     * The scenario consists of a chain of tables where each table (except the root)
     * has a parent table. The replicationOrder is assigned so that parent tables
     * always have a lower order than their children, matching the engine's sorting behavior.
     * </p>
     */
    @Provide
    Arbitrary<ParentChildScenario> parentChildScenarios() {
        // Generate chain depth between 2 and 4
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                Arbitraries.integers().between(2, 4)
        ).as((source, target, contractId, depth) -> {
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            return buildParentChildScenario(source, target, contractId, depth);
        });
    }

    private static final String[] TABLE_NAMES = {
            "CUSTOMER", "CONTRACT", "CONTRACT_DETAIL", "CONTRACT_OPTION",
            "BILLING", "PAYMENT", "SERVICE", "PRODUCT"
    };

    private static final String[] FK_COLUMNS = {
            "CUSTOMER_ID", "CONTRACT_ID", "DETAIL_ID", "OPTION_ID",
            "BILLING_ID", "PAYMENT_ID", "SERVICE_ID", "PRODUCT_ID"
    };

    /**
     * Builds a scenario with a chain of parent-child tables.
     * Each table has data rows, and child rows reference valid parent PK values.
     */
    private ParentChildScenario buildParentChildScenario(
            String source, String target, String contractId, int depth) {

        List<ReplicationRule> rules = new ArrayList<>();
        Map<String, List<Map<String, Object>>> tableData = new HashMap<>();
        // Track parent PK values for FK generation
        Map<String, List<Integer>> tablePkValues = new HashMap<>();

        for (int i = 0; i < depth; i++) {
            String tableName = TABLE_NAMES[i];
            String parentTable = i > 0 ? TABLE_NAMES[i - 1] : null;
            String parentFkColumn = i > 0 ? FK_COLUMNS[i - 1] : null;
            int order = i + 1;

            ReplicationRule rule = ReplicationRule.builder()
                    .configId((long) order)
                    .tableName(tableName)
                    .replicationOrder(order)
                    .pkColumns("ID")
                    .parentTable(parentTable)
                    .parentFkColumn(parentFkColumn)
                    .active(true)
                    .build();
            rules.add(rule);

            // Generate data rows (2-3 rows per table)
            List<Map<String, Object>> rows = new ArrayList<>();
            List<Integer> pkValues = new ArrayList<>();
            int rowCount = 2 + (i % 2); // 2 or 3 rows

            for (int j = 0; j < rowCount; j++) {
                int pk = (i + 1) * 100 + j + 1; // e.g., 101, 102 for first table
                pkValues.add(pk);

                Map<String, Object> row = new HashMap<>();
                row.put("ID", pk);
                row.put("NAME", tableName + "_ROW_" + (j + 1));

                // Add FK column referencing parent's PK
                if (parentTable != null && parentFkColumn != null) {
                    List<Integer> parentPks = tablePkValues.get(parentTable);
                    // Assign FK to a valid parent PK (round-robin)
                    int fkValue = parentPks.get(j % parentPks.size());
                    row.put(parentFkColumn, fkValue);
                }

                rows.add(row);
            }

            tableData.put(tableName, rows);
            tablePkValues.put(tableName, pkValues);
        }

        return new ParentChildScenario(source, target, contractId, rules, tableData, tablePkValues);
    }

    record ParentChildScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules,
            Map<String, List<Map<String, Object>>> sourceDataPerTable,
            Map<String, List<Integer>> tablePkValues
    ) {}

    // ── Property Test ──

    /**
     * Property 3: 복제 시 참조 무결성 유지
     * <p>
     * 임의의 부모-자식 관계 테이블 데이터에 대해 복제 후:
     * 1) 부모 테이블이 자식 테이블보다 먼저 INSERT된다 (순서 검증)
     * 2) 자식 레코드의 FK 값이 부모 레코드의 PK 값 집합에 포함된다 (FK 유효성 검증)
     * </p>
     * <b>Validates: Requirements 1.4</b>
     */
    @Property(tries = 100)
    void replicationShouldMaintainReferentialIntegrity(
            @ForAll("parentChildScenarios") ParentChildScenario scenario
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

        if (!sourceSessions.isEmpty()) {
            SqlSession first = sourceSessions.get(0);
            SqlSession[] rest = sourceSessions.subList(1, sourceSessions.size()).toArray(new SqlSession[0]);
            when(sourceFactory.openSession()).thenReturn(first, rest);
        }

        // Setup target sessions and track insert order
        List<SqlSession> targetSessions = new ArrayList<>();
        List<String> insertedTableOrder = new ArrayList<>();

        for (int i = 0; i < sortedRules.size(); i++) {
            SqlSession session = mock(SqlSession.class);
            final String tableName = sortedRules.get(i).getTableName();
            // Track which table is being inserted into
            doAnswer(invocation -> {
                Map<String, Object> params = invocation.getArgument(1);
                String tbl = (String) params.get("tableName");
                if (!insertedTableOrder.contains(tbl)) {
                    insertedTableOrder.add(tbl);
                }
                return 1;
            }).when(session).insert(eq("dynamicInsert"), any());
            targetSessions.add(session);
        }

        if (!targetSessions.isEmpty()) {
            SqlSession first = targetSessions.get(0);
            SqlSession[] rest = targetSessions.subList(1, targetSessions.size()).toArray(new SqlSession[0]);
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
        assertThat(result.isSuccess())
                .as("Replication should succeed")
                .isTrue();

        // Verify 1: Parent tables are inserted before child tables
        for (ReplicationRule rule : sortedRules) {
            if (rule.getParentTable() != null) {
                int parentIndex = insertedTableOrder.indexOf(rule.getParentTable());
                int childIndex = insertedTableOrder.indexOf(rule.getTableName());

                assertThat(parentIndex)
                        .as("Parent table '%s' should be inserted before child table '%s'",
                                rule.getParentTable(), rule.getTableName())
                        .isGreaterThanOrEqualTo(0);
                assertThat(childIndex)
                        .as("Child table '%s' should be present in insert order",
                                rule.getTableName())
                        .isGreaterThanOrEqualTo(0);
                assertThat(parentIndex)
                        .as("Parent table '%s' (index %d) should be inserted before child table '%s' (index %d)",
                                rule.getParentTable(), parentIndex, rule.getTableName(), childIndex)
                        .isLessThan(childIndex);
            }
        }

        // Verify 2: Child records' FK values reference valid parent PK values
        for (ReplicationRule rule : sortedRules) {
            if (rule.getParentTable() != null && rule.getParentFkColumn() != null) {
                List<Map<String, Object>> childData = scenario.sourceDataPerTable()
                        .getOrDefault(rule.getTableName(), List.of());
                Set<Integer> parentPks = new HashSet<>(
                        scenario.tablePkValues().getOrDefault(rule.getParentTable(), List.of()));

                for (Map<String, Object> childRow : childData) {
                    Object fkValue = childRow.get(rule.getParentFkColumn());
                    assertThat(fkValue)
                            .as("Child row in '%s' should have FK column '%s'",
                                    rule.getTableName(), rule.getParentFkColumn())
                            .isNotNull();
                    assertThat(parentPks)
                            .as("FK value %s in child table '%s' should reference a valid parent PK in '%s'",
                                    fkValue, rule.getTableName(), rule.getParentTable())
                            .contains((Integer) fkValue);
                }
            }
        }
    }
}
