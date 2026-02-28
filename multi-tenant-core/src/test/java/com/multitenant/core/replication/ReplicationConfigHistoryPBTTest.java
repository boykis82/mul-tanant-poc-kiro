package com.multitenant.core.replication;

import java.time.LocalDateTime;
import java.util.List;

import net.jqwik.api.*;

import com.multitenant.api.model.ReplicationRule;
import com.multitenant.internal.entity.ReplicationConfigEntity;
import com.multitenant.internal.entity.ReplicationConfigHistoryEntity;
import com.multitenant.internal.mapper.ReplicationConfigHistoryMapper;
import com.multitenant.internal.mapper.ReplicationConfigMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Property 17: 설정 변경 이력 기록
 * <p>
 * 임의의 Replication Config 변경 시 변경 이력(변경 전/후 값, 변경자, 변경 시각)이 기록되는지 검증.
 * INSERT 시에는 beforeValue가 null이고 afterValue가 기록되며,
 * UPDATE 시에는 beforeValue와 afterValue가 모두 기록되어야 한다.
 * </p>
 * <b>Validates: Requirements 5.4</b>
 */
@Tag("Feature: multi-tenant-poc, Property 17: 설정 변경 이력 기록")
class ReplicationConfigHistoryPBTTest {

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
    Arbitrary<ReplicationRule> newRules() {
        return Combinators.combine(tableNames(), replicationOrders(), pkColumnNames())
                .as((tableName, order, pkCol) -> ReplicationRule.builder()
                        .configId(null) // new rule — no existing ID
                        .tableName(tableName)
                        .replicationOrder(order)
                        .pkColumns(pkCol)
                        .active(true)
                        .build());
    }

    @Provide
    Arbitrary<ReplicationRule> existingRules() {
        return Combinators.combine(
                Arbitraries.longs().between(1L, 10000L),
                tableNames(),
                replicationOrders(),
                pkColumnNames()
        ).as((id, tableName, order, pkCol) -> ReplicationRule.builder()
                .configId(id)
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns(pkCol)
                .active(true)
                .build());
    }

    // ── Property Tests ──

    /**
     * Property 17 (INSERT): 새 규칙 저장 시 변경 이력이 기록되는지 검증.
     * <ul>
     *   <li>changeType = "INSERT"</li>
     *   <li>beforeValue = null</li>
     *   <li>afterValue ≠ null (저장된 엔티티의 JSON)</li>
     *   <li>changedBy ≠ null</li>
     *   <li>changedAt ≠ null</li>
     * </ul>
     * <b>Validates: Requirements 5.4</b>
     */
    @Property(tries = 100)
    void newRuleSaveShouldRecordInsertHistory(
            @ForAll("newRules") ReplicationRule newRule
    ) {
        // Setup mocks
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // No existing configs (avoids duplicate order validation failure)
        when(configMapper.selectAll()).thenReturn(List.of());

        LocalDateTime beforeSave = LocalDateTime.now();

        // Act: save new rule
        service.saveReplicationRule(newRule);

        // Assert: history was recorded
        var captor = org.mockito.ArgumentCaptor.forClass(ReplicationConfigHistoryEntity.class);
        verify(historyMapper, times(1)).insert(captor.capture());

        ReplicationConfigHistoryEntity recorded = captor.getValue();
        assertThat(recorded.getChangeType()).isEqualTo("INSERT");
        assertThat(recorded.getBeforeValue()).isNull();
        assertThat(recorded.getAfterValue()).isNotNull();
        assertThat(recorded.getAfterValue()).contains(newRule.getTableName());
        assertThat(recorded.getChangedBy()).isNotNull();
        assertThat(recorded.getChangedBy()).isNotBlank();
        assertThat(recorded.getChangedAt()).isNotNull();
        assertThat(recorded.getChangedAt()).isAfterOrEqualTo(beforeSave);
    }

    /**
     * Property 17 (UPDATE): 기존 규칙 수정 시 변경 이력이 기록되는지 검증.
     * <ul>
     *   <li>changeType = "UPDATE"</li>
     *   <li>beforeValue ≠ null (변경 전 엔티티의 JSON)</li>
     *   <li>afterValue ≠ null (변경 후 엔티티의 JSON)</li>
     *   <li>changedBy ≠ null</li>
     *   <li>changedAt ≠ null</li>
     * </ul>
     * <b>Validates: Requirements 5.4</b>
     */
    @Property(tries = 100)
    void existingRuleUpdateShouldRecordUpdateHistory(
            @ForAll("existingRules") ReplicationRule updatedRule
    ) {
        // Setup mocks
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // Simulate existing entity in DB (before update)
        ReplicationConfigEntity existingEntity = ReplicationConfigEntity.builder()
                .configId(updatedRule.getConfigId())
                .tableName("OLD_TABLE")
                .replOrder(updatedRule.getReplicationOrder())
                .pkColumns("OLD_PK")
                .isActive("Y")
                .build();

        when(configMapper.selectById(updatedRule.getConfigId())).thenReturn(existingEntity);
        // Return the existing entity in selectAll so duplicate order check passes (same configId)
        when(configMapper.selectAll()).thenReturn(List.of(existingEntity));

        LocalDateTime beforeSave = LocalDateTime.now();

        // Act: update existing rule
        service.saveReplicationRule(updatedRule);

        // Assert: history was recorded with UPDATE type
        var captor = org.mockito.ArgumentCaptor.forClass(ReplicationConfigHistoryEntity.class);
        verify(historyMapper, times(1)).insert(captor.capture());

        ReplicationConfigHistoryEntity recorded = captor.getValue();
        assertThat(recorded.getConfigId()).isEqualTo(updatedRule.getConfigId());
        assertThat(recorded.getChangeType()).isEqualTo("UPDATE");
        assertThat(recorded.getBeforeValue()).isNotNull();
        assertThat(recorded.getBeforeValue()).contains("OLD_TABLE");
        assertThat(recorded.getAfterValue()).isNotNull();
        assertThat(recorded.getAfterValue()).contains(updatedRule.getTableName());
        assertThat(recorded.getChangedBy()).isNotNull();
        assertThat(recorded.getChangedBy()).isNotBlank();
        assertThat(recorded.getChangedAt()).isNotNull();
        assertThat(recorded.getChangedAt()).isAfterOrEqualTo(beforeSave);
    }
}
