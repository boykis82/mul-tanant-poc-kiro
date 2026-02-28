package com.multitenant.core.replication;

import java.util.List;

import net.jqwik.api.*;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;

import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.multitenant.api.model.ReplicationRule;
import com.multitenant.internal.entity.ReplicationConfigEntity;
import com.multitenant.internal.entity.ReplicationConfigHistoryEntity;
import com.multitenant.internal.mapper.ReplicationConfigHistoryMapper;
import com.multitenant.internal.mapper.ReplicationConfigMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Property 8: 설정 동적 반영
 * <p>
 * 임의의 Replication Config 변경 후 복제 실행 시 새로운 설정이 즉시 반영되는지 검증.
 * saveReplicationRule 호출 후 getReplicationRules 호출 시 캐시가 무효화되어
 * 새로운 설정이 즉시 반영되어야 한다 (애플리케이션 재시작 없이).
 * </p>
 * <b>Validates: Requirements 1.3, 5.2</b>
 */
@Tag("Feature: multi-tenant-poc, Property 8: 설정 동적 반영")
class ReplicationConfigServiceImplPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tableNames() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(20)
                .map(String::toUpperCase);
    }

    @Provide
    Arbitrary<Integer> replicationOrders() {
        return Arbitraries.integers().between(1, 1000);
    }

    @Provide
    Arbitrary<String> pkColumnNames() {
        return Arbitraries.of("ID", "CONTRACT_ID", "SEQ_NO", "PK_COL", "RECORD_ID");
    }

    @Provide
    Arbitrary<ReplicationRule> validRules() {
        return Combinators.combine(tableNames(), replicationOrders(), pkColumnNames())
                .as((tableName, order, pkCol) -> ReplicationRule.builder()
                        .tableName(tableName)
                        .replicationOrder(order)
                        .pkColumns(pkCol)
                        .active(true)
                        .build());
    }

    // ── Property Tests ──

    /**
     * Property 8: 설정 동적 반영
     * <p>
     * 임의의 Replication Config 변경 후 getReplicationRules 호출 시
     * 새로운 설정이 즉시 반영되는지 검증한다.
     * </p>
     * <b>Validates: Requirements 1.3, 5.2</b>
     */
    @Property(tries = 100)
    void configChangeShouldBeReflectedImmediately(
            @ForAll("validRules") ReplicationRule initialRule,
            @ForAll("validRules") ReplicationRule updatedRule
    ) {
        // Ensure distinct table names and orders to avoid validation conflicts
        if (initialRule.getTableName().equals(updatedRule.getTableName())) {
            return; // skip if same table name generated
        }
        if (initialRule.getReplicationOrder() == updatedRule.getReplicationOrder()) {
            return; // skip if same order generated
        }

        // Setup mocks fresh for each property trial
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // Phase 1: Initial state - one active rule
        ReplicationConfigEntity initialEntity = ReplicationConfigEntity.builder()
                .configId(1L)
                .tableName(initialRule.getTableName())
                .replOrder(initialRule.getReplicationOrder())
                .pkColumns(initialRule.getPkColumns())
                .isActive("Y")
                .build();

        when(configMapper.selectActiveRules()).thenReturn(List.of(initialEntity));
        when(configMapper.selectAll()).thenReturn(List.of(initialEntity));

        // First call: populates cache with initial rule
        List<ReplicationRule> rulesBeforeChange = service.getReplicationRules("C001");
        assertThat(rulesBeforeChange).hasSize(1);
        assertThat(rulesBeforeChange.get(0).getTableName()).isEqualTo(initialRule.getTableName());
        assertThat(rulesBeforeChange.get(0).getReplicationOrder()).isEqualTo(initialRule.getReplicationOrder());

        // Phase 2: Save a new rule (this should invalidate cache)
        updatedRule.setConfigId(null); // new rule, no existing ID
        service.saveReplicationRule(updatedRule);

        // Phase 3: After save, mapper should return both rules
        ReplicationConfigEntity updatedEntity = ReplicationConfigEntity.builder()
                .configId(2L)
                .tableName(updatedRule.getTableName())
                .replOrder(updatedRule.getReplicationOrder())
                .pkColumns(updatedRule.getPkColumns())
                .isActive("Y")
                .build();

        when(configMapper.selectActiveRules()).thenReturn(List.of(initialEntity, updatedEntity));

        // getReplicationRules should now reflect the new config (cache was invalidated)
        List<ReplicationRule> rulesAfterChange = service.getReplicationRules("C001");

        // The new config should be immediately reflected
        assertThat(rulesAfterChange).hasSize(2);
        assertThat(rulesAfterChange)
                .extracting(ReplicationRule::getTableName)
                .contains(initialRule.getTableName(), updatedRule.getTableName());

        // Verify mapper was called twice (once before save, once after cache invalidation)
        verify(configMapper, times(2)).selectActiveRules();
    }
}
