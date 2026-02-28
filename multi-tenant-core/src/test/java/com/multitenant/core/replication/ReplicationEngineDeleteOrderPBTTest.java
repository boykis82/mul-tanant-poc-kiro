package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.TableReplicationDetail;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Property 4: 삭제 순서는 복제 순서의 역순
 * <p>
 * 임의의 Replication Config에 대해, 삭제 시 실행되는 테이블 순서는
 * 복제 시 실행되는 테이블 순서의 정확한 역순이어야 한다.
 * 이는 참조 무결성을 유지하기 위해 자식 테이블부터 삭제하기 위함이다.
 * </p>
 * <b>Validates: Requirements 2.2</b>
 */
@Tag("Feature: multi-tenant-poc, Property 4: 삭제 순서는 복제 순서의 역순")
class ReplicationEngineDeleteOrderPBTTest {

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

    /**
     * Generates a list of rules with unique table names and unique replication orders.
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
        .list().ofMinSize(2).ofMaxSize(6)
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
     * Generates a delete-order scenario with rules and tenant info.
     */
    @Provide
    Arbitrary<DeleteOrderScenario> deleteOrderScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                uniqueRuleLists()
        ).as((source, target, contractId, rules) -> {
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            return new DeleteOrderScenario(source, target, contractId, rules);
        });
    }

    record DeleteOrderScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<ReplicationRule> rules
    ) {}

    // ── Property Test ──

    /**
     * Property 4: 삭제 순서는 복제 순서의 역순
     * <p>
     * 임의의 Replication Config에 대해 삭제 테이블 순서가 복제 순서의 정확한 역순인지 검증.
     * deleteReplicated() 호출 후 결과의 tableDetails 순서가
     * replicationOrder 오름차순의 역순과 일치하는지 확인한다.
     * </p>
     * <b>Validates: Requirements 2.2</b>
     */
    @Property(tries = 100)
    void deleteOrderShouldBeExactReverseOfReplicationOrder(
            @ForAll("deleteOrderScenarios") DeleteOrderScenario scenario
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

        // Compute expected replication order (ascending by replicationOrder)
        List<String> replicationOrder = scenario.rules().stream()
                .filter(ReplicationRule::isActive)
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
                .map(ReplicationRule::getTableName)
                .toList();

        // Expected delete order = exact reverse of replication order
        List<String> expectedDeleteOrder = new ArrayList<>(replicationOrder);
        Collections.reverse(expectedDeleteOrder);

        // Reversed rules (as the engine would sort them)
        List<ReplicationRule> reversedRules = scenario.rules().stream()
                .filter(ReplicationRule::isActive)
                .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder).reversed())
                .toList();

        // ── Setup target factory sessions ──
        // 1. Active business check session (returns empty = no active references)
        SqlSession checkSession = mock(SqlSession.class);
        doReturn(List.of()).when(checkSession).selectList(anyString(), any());

        // 2. For each table (reversed order): backup select session + delete session
        List<SqlSession> allTargetSessions = new ArrayList<>();
        allTargetSessions.add(checkSession);

        for (ReplicationRule rule : reversedRules) {
            // Backup select session - returns some data
            SqlSession selectSession = mock(SqlSession.class);
            Map<String, Object> row = new HashMap<>();
            row.put("ID", 1);
            row.put("CONTRACT_ID", scenario.contractId());
            doReturn(List.of(row)).when(selectSession).selectList(anyString(), any());
            allTargetSessions.add(selectSession);

            // Delete session - succeeds with 1 record
            SqlSession deleteSession = mock(SqlSession.class);
            when(deleteSession.delete(anyString(), any())).thenReturn(1);
            allTargetSessions.add(deleteSession);
        }

        // Wire up target factory sessions
        SqlSession first = allTargetSessions.get(0);
        SqlSession[] rest = allTargetSessions.subList(1, allTargetSessions.size())
                .toArray(new SqlSession[0]);
        when(targetFactory.openSession()).thenReturn(first, rest);

        // ── Execute delete ──
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .build();

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        // ── Verify: deletion succeeded ──
        assertThat(result.isSuccess())
                .as("Deletion should succeed")
                .isTrue();

        // ── Verify: tableDetails order matches expected delete order (reverse of replication) ──
        List<String> actualDeleteOrder = result.getTableDetails().stream()
                .map(TableReplicationDetail::getTableName)
                .toList();

        assertThat(actualDeleteOrder)
                .as("Delete order should be the exact reverse of replication order. " +
                    "Replication order: %s, Expected delete order: %s", replicationOrder, expectedDeleteOrder)
                .isEqualTo(expectedDeleteOrder);

        // ── Verify: the number of tables processed matches ──
        assertThat(result.getTableDetails()).hasSize(scenario.rules().size());

        // ── Verify: all tables were successfully deleted ──
        for (TableReplicationDetail detail : result.getTableDetails()) {
            assertThat(detail.getStatus())
                    .as("Table %s should be successfully deleted", detail.getTableName())
                    .isEqualTo("SUCCESS");
        }
    }
}
