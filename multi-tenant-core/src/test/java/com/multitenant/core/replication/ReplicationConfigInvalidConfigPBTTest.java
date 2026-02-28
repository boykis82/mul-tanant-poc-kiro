package com.multitenant.core.replication;

import java.util.List;

import net.jqwik.api.*;

import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.ValidationResult;
import com.multitenant.internal.entity.ReplicationConfigEntity;
import com.multitenant.internal.mapper.ReplicationConfigHistoryMapper;
import com.multitenant.internal.mapper.ReplicationConfigMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Property 18: 유효하지 않은 설정 거부
 * <p>
 * 임의의 유효하지 않은 설정(존재하지 않는 테이블명, 순환 참조, 중복 순서)에 대해
 * 설정 적용 거부 및 실패 사유 반환 검증.
 * </p>
 * <b>Validates: Requirements 5.5</b>
 */
@Tag("Feature: multi-tenant-poc, Property 18: 유효하지 않은 설정 거부")
class ReplicationConfigInvalidConfigPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tableNames() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(15)
                .map(String::toUpperCase);
    }

    @Provide
    Arbitrary<Integer> positiveOrders() {
        return Arbitraries.integers().between(1, 500);
    }

    @Provide
    Arbitrary<String> pkColumnNames() {
        return Arbitraries.of("ID", "CONTRACT_ID", "SEQ_NO", "PK_COL", "RECORD_ID");
    }

    // ── Property Tests ──

    /**
     * Property 18 (존재하지 않는 부모 테이블): 부모 테이블이 복제 설정에 존재하지 않으면
     * 설정이 거부되고 실패 사유가 반환되어야 한다.
     * <p><b>Validates: Requirements 5.5</b></p>
     */
    @Property(tries = 100)
    void nonExistentParentTableShouldBeRejected(
            @ForAll("tableNames") String tableName,
            @ForAll("tableNames") String nonExistentParent,
            @ForAll("positiveOrders") int order,
            @ForAll("pkColumnNames") String pkCol
    ) {
        // Ensure parent is different from table to avoid triggering self-reference check instead
        if (tableName.equals(nonExistentParent)) {
            return;
        }

        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // No existing configs — so the parent table cannot exist
        when(configMapper.selectAll()).thenReturn(List.of());

        ReplicationRule rule = ReplicationRule.builder()
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns(pkCol)
                .parentTable(nonExistentParent)
                .parentFkColumn("FK_COL")
                .active(true)
                .build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).isNotEmpty();
        assertThat(result.getErrors().stream().anyMatch(e -> e.contains(nonExistentParent))).isTrue();
    }

    /**
     * Property 18 (순환 참조 — 자기 참조): 테이블이 자기 자신을 부모로 참조하면
     * 설정이 거부되고 순환 참조 실패 사유가 반환되어야 한다.
     * <p><b>Validates: Requirements 5.5</b></p>
     */
    @Property(tries = 100)
    void selfReferenceShouldBeRejected(
            @ForAll("tableNames") String tableName,
            @ForAll("positiveOrders") int order,
            @ForAll("pkColumnNames") String pkCol
    ) {
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        when(configMapper.selectAll()).thenReturn(List.of());

        ReplicationRule rule = ReplicationRule.builder()
                .tableName(tableName)
                .replicationOrder(order)
                .pkColumns(pkCol)
                .parentTable(tableName) // self-reference
                .parentFkColumn("FK_COL")
                .active(true)
                .build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).isNotEmpty();
        assertThat(result.getErrors().stream().anyMatch(e -> e.contains("순환 참조"))).isTrue();
    }

    /**
     * Property 18 (중복 순서): 다른 설정에서 이미 사용 중인 복제 순서를 지정하면
     * 설정이 거부되고 중복 순서 실패 사유가 반환되어야 한다.
     * <p><b>Validates: Requirements 5.5</b></p>
     */
    @Property(tries = 100)
    void duplicateOrderShouldBeRejected(
            @ForAll("tableNames") String tableName,
            @ForAll("positiveOrders") int duplicateOrder,
            @ForAll("pkColumnNames") String pkCol
    ) {
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // Existing config already uses this order with a different configId
        ReplicationConfigEntity existing = ReplicationConfigEntity.builder()
                .configId(999L)
                .tableName("EXISTING_TABLE")
                .replOrder(duplicateOrder)
                .pkColumns("ID")
                .isActive("Y")
                .build();

        when(configMapper.selectAll()).thenReturn(List.of(existing));

        // New rule (no configId) with the same order
        ReplicationRule rule = ReplicationRule.builder()
                .tableName(tableName)
                .replicationOrder(duplicateOrder)
                .pkColumns(pkCol)
                .active(true)
                .build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).isNotEmpty();
        assertThat(result.getErrors().stream()
                .anyMatch(e -> e.contains("순서") && e.contains(String.valueOf(duplicateOrder))))
                .isTrue();
    }

    /**
     * Property 18 (간접 순환 참조): A→B→C→A 형태의 간접 순환 참조가 존재하면
     * 설정이 거부되고 순환 참조 실패 사유가 반환되어야 한다.
     * <p><b>Validates: Requirements 5.5</b></p>
     */
    @Property(tries = 100)
    void indirectCircularReferenceShouldBeRejected(
            @ForAll("positiveOrders") int orderA,
            @ForAll("positiveOrders") int orderB,
            @ForAll("positiveOrders") int orderC
    ) {
        // Ensure distinct orders to avoid duplicate order errors
        if (orderA == orderB || orderB == orderC || orderA == orderC) {
            return;
        }

        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        // Existing chain: TABLE_B -> TABLE_C (B's parent is C)
        // and TABLE_C -> TABLE_A (C's parent is A)
        ReplicationConfigEntity entityB = ReplicationConfigEntity.builder()
                .configId(2L)
                .tableName("TABLE_B")
                .replOrder(orderB)
                .pkColumns("ID")
                .parentTable("TABLE_C")
                .parentFkColumn("FK_C")
                .isActive("Y")
                .build();

        ReplicationConfigEntity entityC = ReplicationConfigEntity.builder()
                .configId(3L)
                .tableName("TABLE_C")
                .replOrder(orderC)
                .pkColumns("ID")
                .parentTable("TABLE_A")
                .parentFkColumn("FK_A")
                .isActive("Y")
                .build();

        // TABLE_A already exists in config
        ReplicationConfigEntity entityA = ReplicationConfigEntity.builder()
                .configId(1L)
                .tableName("TABLE_A")
                .replOrder(orderA)
                .pkColumns("ID")
                .isActive("Y")
                .build();

        when(configMapper.selectAll()).thenReturn(List.of(entityA, entityB, entityC));

        // Now try to update TABLE_A to have parent TABLE_B → creates cycle A→B→C→A
        ReplicationRule rule = ReplicationRule.builder()
                .configId(1L)
                .tableName("TABLE_A")
                .replicationOrder(orderA)
                .pkColumns("ID")
                .parentTable("TABLE_B")
                .parentFkColumn("FK_B")
                .active(true)
                .build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).isNotEmpty();
        assertThat(result.getErrors().stream().anyMatch(e -> e.contains("순환 참조"))).isTrue();
    }

    /**
     * Property 18 (종합): 임의의 유효하지 않은 설정에 대해 validateConfig는 항상
     * valid=false를 반환하고 하나 이상의 오류 사유를 포함해야 한다.
     * 유효하지 않은 설정 유형을 무작위로 선택하여 검증한다.
     * <p><b>Validates: Requirements 5.5</b></p>
     */
    @Property(tries = 100)
    void anyInvalidConfigShouldBeRejectedWithReasons(
            @ForAll("invalidConfigScenarios") InvalidConfigScenario scenario
    ) {
        ReplicationConfigMapper configMapper = mock(ReplicationConfigMapper.class);
        ReplicationConfigHistoryMapper historyMapper = mock(ReplicationConfigHistoryMapper.class);
        ReplicationConfigServiceImpl service = new ReplicationConfigServiceImpl(configMapper, historyMapper);

        when(configMapper.selectAll()).thenReturn(scenario.existingConfigs());

        ValidationResult result = service.validateConfig(scenario.rule());

        assertThat(result.isValid())
                .as("Invalid config scenario '%s' should be rejected", scenario.description())
                .isFalse();
        assertThat(result.getErrors())
                .as("Rejection of '%s' should include error reasons", scenario.description())
                .isNotEmpty();
    }

    // ── Scenario model and provider ──

    record InvalidConfigScenario(
            String description,
            ReplicationRule rule,
            List<ReplicationConfigEntity> existingConfigs
    ) {}

    @Provide
    Arbitrary<InvalidConfigScenario> invalidConfigScenarios() {
        return Arbitraries.oneOf(
                blankTableNameScenario(),
                nonPositiveOrderScenario(),
                blankPkColumnsScenario(),
                duplicateOrderScenario(),
                selfReferenceScenario(),
                nonExistentParentScenario(),
                missingFkColumnScenario()
        );
    }

    private Arbitrary<InvalidConfigScenario> blankTableNameScenario() {
        return Combinators.combine(positiveOrders(), pkColumnNames())
                .as((order, pk) -> new InvalidConfigScenario(
                        "blank table name",
                        ReplicationRule.builder()
                                .tableName("")
                                .replicationOrder(order)
                                .pkColumns(pk)
                                .active(true)
                                .build(),
                        List.of()
                ));
    }

    private Arbitrary<InvalidConfigScenario> nonPositiveOrderScenario() {
        return Combinators.combine(
                tableNames(),
                Arbitraries.integers().between(-100, 0),
                pkColumnNames()
        ).as((table, order, pk) -> new InvalidConfigScenario(
                "non-positive order",
                ReplicationRule.builder()
                        .tableName(table)
                        .replicationOrder(order)
                        .pkColumns(pk)
                        .active(true)
                        .build(),
                List.of()
        ));
    }

    private Arbitrary<InvalidConfigScenario> blankPkColumnsScenario() {
        return Combinators.combine(tableNames(), positiveOrders())
                .as((table, order) -> new InvalidConfigScenario(
                        "blank PK columns",
                        ReplicationRule.builder()
                                .tableName(table)
                                .replicationOrder(order)
                                .pkColumns("")
                                .active(true)
                                .build(),
                        List.of()
                ));
    }

    private Arbitrary<InvalidConfigScenario> duplicateOrderScenario() {
        return Combinators.combine(tableNames(), positiveOrders(), pkColumnNames())
                .as((table, order, pk) -> new InvalidConfigScenario(
                        "duplicate order",
                        ReplicationRule.builder()
                                .tableName(table)
                                .replicationOrder(order)
                                .pkColumns(pk)
                                .active(true)
                                .build(),
                        List.of(ReplicationConfigEntity.builder()
                                .configId(999L)
                                .tableName("OTHER_TABLE")
                                .replOrder(order)
                                .pkColumns("ID")
                                .isActive("Y")
                                .build())
                ));
    }

    private Arbitrary<InvalidConfigScenario> selfReferenceScenario() {
        return Combinators.combine(tableNames(), positiveOrders(), pkColumnNames())
                .as((table, order, pk) -> new InvalidConfigScenario(
                        "self-reference",
                        ReplicationRule.builder()
                                .tableName(table)
                                .replicationOrder(order)
                                .pkColumns(pk)
                                .parentTable(table)
                                .parentFkColumn("FK_COL")
                                .active(true)
                                .build(),
                        List.of()
                ));
    }

    private Arbitrary<InvalidConfigScenario> nonExistentParentScenario() {
        return Combinators.combine(tableNames(), positiveOrders(), pkColumnNames())
                .as((table, order, pk) -> {
                    // Generate a parent name guaranteed to differ from table
                    String parent = table + "_PARENT";
                    return new InvalidConfigScenario(
                            "non-existent parent table",
                            ReplicationRule.builder()
                                    .tableName(table)
                                    .replicationOrder(order)
                                    .pkColumns(pk)
                                    .parentTable(parent)
                                    .parentFkColumn("FK_COL")
                                    .active(true)
                                    .build(),
                            List.of() // parent not in existing configs
                    );
                });
    }

    private Arbitrary<InvalidConfigScenario> missingFkColumnScenario() {
        return Combinators.combine(tableNames(), positiveOrders(), pkColumnNames())
                .as((table, order, pk) -> {
                    String parent = table + "_PARENT";
                    return new InvalidConfigScenario(
                            "missing FK column with parent table",
                            ReplicationRule.builder()
                                    .tableName(table)
                                    .replicationOrder(order)
                                    .pkColumns(pk)
                                    .parentTable(parent)
                                    .parentFkColumn(null) // missing FK column
                                    .active(true)
                                    .build(),
                            List.of(ReplicationConfigEntity.builder()
                                    .configId(100L)
                                    .tableName(parent)
                                    .replOrder(order + 1)
                                    .pkColumns("ID")
                                    .isActive("Y")
                                    .build())
                    );
                });
    }
}
