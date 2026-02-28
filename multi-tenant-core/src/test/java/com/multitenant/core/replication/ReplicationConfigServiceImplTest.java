package com.multitenant.core.replication;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.multitenant.api.model.ConfigChangeHistory;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.ValidationResult;
import com.multitenant.internal.entity.ReplicationConfigEntity;
import com.multitenant.internal.entity.ReplicationConfigHistoryEntity;
import com.multitenant.internal.mapper.ReplicationConfigHistoryMapper;
import com.multitenant.internal.mapper.ReplicationConfigMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicationConfigServiceImplTest {

    @Mock
    private ReplicationConfigMapper configMapper;
    @Mock
    private ReplicationConfigHistoryMapper historyMapper;

    private ReplicationConfigServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ReplicationConfigServiceImpl(configMapper, historyMapper);
    }

    // ── getReplicationRules ──

    @Test
    @DisplayName("getReplicationRules: 활성 규칙을 조회하고 캐시에 저장한다")
    void getReplicationRules_returnsActiveRulesAndCaches() {
        List<ReplicationConfigEntity> entities = List.of(
                createEntity(1L, "CONTRACT", 1, "Y"),
                createEntity(2L, "CONTRACT_DETAIL", 2, "Y")
        );
        when(configMapper.selectActiveRules()).thenReturn(entities);

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules).hasSize(2);
        assertThat(rules.get(0).getTableName()).isEqualTo("CONTRACT");
        assertThat(rules.get(1).getTableName()).isEqualTo("CONTRACT_DETAIL");

        // 두 번째 호출은 캐시에서 반환 (mapper 호출 1회만)
        service.getReplicationRules("C002");
        verify(configMapper, times(1)).selectActiveRules();
    }

    @Test
    @DisplayName("getReplicationRules: 활성 규칙이 없으면 빈 리스트를 반환한다")
    void getReplicationRules_returnsEmptyWhenNoActiveRules() {
        when(configMapper.selectActiveRules()).thenReturn(List.of());

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules).isEmpty();
    }

    // ── saveReplicationRule ──

    @Test
    @DisplayName("saveReplicationRule: 새 규칙을 저장하고 INSERT 이력을 기록한다")
    void saveReplicationRule_insertsNewRuleAndRecordsHistory() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .tableName("NEW_TABLE").replicationOrder(1)
                .pkColumns("ID").active(true).build();

        service.saveReplicationRule(rule);

        verify(configMapper).insert(any(ReplicationConfigEntity.class));
        ArgumentCaptor<ReplicationConfigHistoryEntity> captor =
                ArgumentCaptor.forClass(ReplicationConfigHistoryEntity.class);
        verify(historyMapper).insert(captor.capture());
        assertThat(captor.getValue().getChangeType()).isEqualTo("INSERT");
        assertThat(captor.getValue().getBeforeValue()).isNull();
        assertThat(captor.getValue().getAfterValue()).contains("NEW_TABLE");
    }

    @Test
    @DisplayName("saveReplicationRule: 기존 규칙을 수정하고 UPDATE 이력을 기록한다")
    void saveReplicationRule_updatesExistingRuleAndRecordsHistory() {
        ReplicationConfigEntity existing = createEntity(1L, "OLD_TABLE", 1, "Y");
        when(configMapper.selectById(1L)).thenReturn(existing);
        when(configMapper.selectAll()).thenReturn(List.of(existing));

        ReplicationRule rule = ReplicationRule.builder()
                .configId(1L).tableName("OLD_TABLE").replicationOrder(1)
                .pkColumns("ID").active(true).build();

        service.saveReplicationRule(rule);

        verify(configMapper).update(any(ReplicationConfigEntity.class));
        ArgumentCaptor<ReplicationConfigHistoryEntity> captor =
                ArgumentCaptor.forClass(ReplicationConfigHistoryEntity.class);
        verify(historyMapper).insert(captor.capture());
        assertThat(captor.getValue().getChangeType()).isEqualTo("UPDATE");
        assertThat(captor.getValue().getBeforeValue()).isNotNull();
    }

    @Test
    @DisplayName("saveReplicationRule: 유효하지 않은 규칙은 예외를 발생시킨다")
    void saveReplicationRule_throwsOnInvalidRule() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .tableName("").replicationOrder(0).build();

        assertThatThrownBy(() -> service.saveReplicationRule(rule))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("설정 유효성 검증 실패");
    }

    @Test
    @DisplayName("saveReplicationRule: 저장 후 캐시가 갱신된다")
    void saveReplicationRule_invalidatesCacheAfterSave() {
        // 캐시 채우기
        List<ReplicationConfigEntity> entities = List.of(createEntity(1L, "TABLE_A", 1, "Y"));
        when(configMapper.selectActiveRules()).thenReturn(entities);
        service.getReplicationRules("C001");

        // 새 규칙 저장
        when(configMapper.selectAll()).thenReturn(entities);
        ReplicationRule newRule = ReplicationRule.builder()
                .tableName("TABLE_B").replicationOrder(2).pkColumns("ID").active(true).build();
        service.saveReplicationRule(newRule);

        // 다시 조회하면 mapper가 다시 호출됨 (캐시 무효화 확인)
        List<ReplicationConfigEntity> updatedEntities = List.of(
                createEntity(1L, "TABLE_A", 1, "Y"),
                createEntity(2L, "TABLE_B", 2, "Y")
        );
        when(configMapper.selectActiveRules()).thenReturn(updatedEntities);
        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules).hasSize(2);
        verify(configMapper, times(2)).selectActiveRules();
    }

    // ── validateConfig ──

    @Test
    @DisplayName("validateConfig: 유효한 규칙은 valid=true를 반환한다")
    void validateConfig_validRuleReturnsTrue() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .tableName("CONTRACT").replicationOrder(1)
                .pkColumns("CONTRACT_ID").active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isTrue();
        assertThat(result.getErrors()).isEmpty();
    }

    @Test
    @DisplayName("validateConfig: 테이블명이 비어있으면 오류를 반환한다")
    void validateConfig_emptyTableNameReturnsError() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .replicationOrder(1).pkColumns("ID").build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("테이블명은 필수"));
    }

    @Test
    @DisplayName("validateConfig: 중복 순서를 감지한다")
    void validateConfig_detectsDuplicateOrder() {
        List<ReplicationConfigEntity> existing = List.of(createEntity(1L, "TABLE_A", 1, "Y"));
        when(configMapper.selectAll()).thenReturn(existing);

        ReplicationRule rule = ReplicationRule.builder()
                .configId(2L).tableName("TABLE_B").replicationOrder(1)
                .pkColumns("ID").active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("이미 사용 중"));
    }

    @Test
    @DisplayName("validateConfig: 자기 참조 순환을 감지한다")
    void validateConfig_detectsSelfReference() {
        when(configMapper.selectAll()).thenReturn(
                List.of(createEntity(1L, "TABLE_A", 1, "Y")));

        ReplicationRule rule = ReplicationRule.builder()
                .configId(2L).tableName("TABLE_A").replicationOrder(2)
                .pkColumns("ID").parentTable("TABLE_A").parentFkColumn("PARENT_ID")
                .active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("순환 참조"));
    }

    @Test
    @DisplayName("validateConfig: 존재하지 않는 부모 테이블을 감지한다")
    void validateConfig_detectsNonExistentParentTable() {
        when(configMapper.selectAll()).thenReturn(List.of());

        ReplicationRule rule = ReplicationRule.builder()
                .configId(1L).tableName("CHILD_TABLE").replicationOrder(1)
                .pkColumns("ID").parentTable("NON_EXISTENT").parentFkColumn("FK_ID")
                .active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("복제 설정에 존재하지 않습니다"));
    }

    @Test
    @DisplayName("validateConfig: 간접 순환 참조를 감지한다")
    void validateConfig_detectsIndirectCircularReference() {
        // A -> B -> C, 새 규칙 C -> A (순환)
        List<ReplicationConfigEntity> existing = List.of(
                createEntityWithParent(1L, "TABLE_A", 1, "Y", null),
                createEntityWithParent(2L, "TABLE_B", 2, "Y", "TABLE_A"),
                createEntityWithParent(3L, "TABLE_C", 3, "Y", "TABLE_B")
        );
        when(configMapper.selectAll()).thenReturn(existing);

        ReplicationRule rule = ReplicationRule.builder()
                .configId(1L).tableName("TABLE_A").replicationOrder(1)
                .pkColumns("ID").parentTable("TABLE_C").parentFkColumn("FK_ID")
                .active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("순환 참조"));
    }

    // ── 설정 구조 검증 (요구사항 1.7, 5.3) ──

    @Test
    @DisplayName("설정 구조: 복제 순서가 올바르게 매핑된다")
    void configStructure_replicationOrderMappedCorrectly() {
        List<ReplicationConfigEntity> entities = List.of(
                createEntity(1L, "CONTRACT", 1, "Y"),
                createEntity(2L, "CONTRACT_DETAIL", 2, "Y"),
                createEntity(3L, "BILLING", 3, "Y")
        );
        when(configMapper.selectActiveRules()).thenReturn(entities);

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules).extracting(ReplicationRule::getReplicationOrder)
                .containsExactly(1, 2, 3);
        assertThat(rules).extracting(ReplicationRule::getTableName)
                .containsExactly("CONTRACT", "CONTRACT_DETAIL", "BILLING");
    }

    @Test
    @DisplayName("설정 구조: 필터 조건이 올바르게 저장·조회된다")
    void configStructure_filterConditionStoredAndRetrieved() {
        ReplicationConfigEntity entity = ReplicationConfigEntity.builder()
                .configId(1L).tableName("CONTRACT").replOrder(1)
                .filterCondition("STATUS = 'ACTIVE' AND TENANT_ID = :tenantId")
                .pkColumns("CONTRACT_ID").isActive("Y").build();
        when(configMapper.selectActiveRules()).thenReturn(List.of(entity));

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules.get(0).getFilterCondition())
                .isEqualTo("STATUS = 'ACTIVE' AND TENANT_ID = :tenantId");
    }

    @Test
    @DisplayName("설정 구조: PK 매핑 정보가 올바르게 매핑된다")
    void configStructure_pkColumnsMappedCorrectly() {
        ReplicationConfigEntity entity = ReplicationConfigEntity.builder()
                .configId(1L).tableName("CONTRACT").replOrder(1)
                .pkColumns("CONTRACT_ID,TENANT_ID").isActive("Y").build();
        when(configMapper.selectActiveRules()).thenReturn(List.of(entity));

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules.get(0).getPkColumns()).isEqualTo("CONTRACT_ID,TENANT_ID");
    }

    @Test
    @DisplayName("설정 구조: 연관 테이블 관계(부모-자식)가 올바르게 매핑된다")
    void configStructure_parentChildRelationshipMappedCorrectly() {
        ReplicationConfigEntity parent = ReplicationConfigEntity.builder()
                .configId(1L).tableName("CONTRACT").replOrder(1)
                .pkColumns("CONTRACT_ID").isActive("Y").build();
        ReplicationConfigEntity child = ReplicationConfigEntity.builder()
                .configId(2L).tableName("CONTRACT_DETAIL").replOrder(2)
                .pkColumns("DETAIL_ID").parentTable("CONTRACT")
                .parentFkColumn("CONTRACT_ID").isActive("Y").build();
        when(configMapper.selectActiveRules()).thenReturn(List.of(parent, child));

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        ReplicationRule parentRule = rules.get(0);
        assertThat(parentRule.getParentTable()).isNull();
        assertThat(parentRule.getParentFkColumn()).isNull();

        ReplicationRule childRule = rules.get(1);
        assertThat(childRule.getParentTable()).isEqualTo("CONTRACT");
        assertThat(childRule.getParentFkColumn()).isEqualTo("CONTRACT_ID");
    }

    @Test
    @DisplayName("validateConfig: PK 컬럼이 비어있으면 오류를 반환한다")
    void validateConfig_emptyPkColumnsReturnsError() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .tableName("CONTRACT").replicationOrder(1).active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("PK 컬럼은 필수"));
    }

    @Test
    @DisplayName("validateConfig: 부모 테이블 지정 시 FK 컬럼 누락이면 오류를 반환한다")
    void validateConfig_parentTableWithoutFkColumnReturnsError() {
        List<ReplicationConfigEntity> existing = List.of(
                createEntity(1L, "CONTRACT", 1, "Y"));
        when(configMapper.selectAll()).thenReturn(existing);

        ReplicationRule rule = ReplicationRule.builder()
                .configId(2L).tableName("CONTRACT_DETAIL").replicationOrder(2)
                .pkColumns("ID").parentTable("CONTRACT").active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("FK 컬럼은 필수"));
    }

    @Test
    @DisplayName("validateConfig: 복제 순서가 0 이하이면 오류를 반환한다")
    void validateConfig_nonPositiveOrderReturnsError() {
        when(configMapper.selectAll()).thenReturn(List.of());
        ReplicationRule rule = ReplicationRule.builder()
                .tableName("CONTRACT").replicationOrder(-1)
                .pkColumns("ID").active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrors()).anyMatch(e -> e.contains("복제 순서는 양수"));
    }

    @Test
    @DisplayName("validateConfig: 동일 configId의 순서 변경은 중복으로 감지하지 않는다")
    void validateConfig_sameConfigIdOrderChangeIsNotDuplicate() {
        List<ReplicationConfigEntity> existing = List.of(
                createEntity(1L, "CONTRACT", 1, "Y"));
        when(configMapper.selectAll()).thenReturn(existing);

        ReplicationRule rule = ReplicationRule.builder()
                .configId(1L).tableName("CONTRACT").replicationOrder(1)
                .pkColumns("ID").active(true).build();

        ValidationResult result = service.validateConfig(rule);

        assertThat(result.isValid()).isTrue();
    }

    @Test
    @DisplayName("설정 구조: 복합 설정 - 다중 테이블 순서·관계·필터가 모두 올바르게 구성된다")
    void configStructure_complexMultiTableConfigWithOrderRelationshipsAndFilters() {
        List<ReplicationConfigEntity> entities = List.of(
                ReplicationConfigEntity.builder()
                        .configId(1L).tableName("CONTRACT").replOrder(1)
                        .pkColumns("CONTRACT_ID").isActive("Y").build(),
                ReplicationConfigEntity.builder()
                        .configId(2L).tableName("CONTRACT_DETAIL").replOrder(2)
                        .filterCondition("STATUS = 'ACTIVE'")
                        .pkColumns("DETAIL_ID").parentTable("CONTRACT")
                        .parentFkColumn("CONTRACT_ID").isActive("Y").build(),
                ReplicationConfigEntity.builder()
                        .configId(3L).tableName("BILLING_ITEM").replOrder(3)
                        .filterCondition("AMOUNT > 0")
                        .pkColumns("ITEM_ID,CONTRACT_ID").parentTable("CONTRACT_DETAIL")
                        .parentFkColumn("DETAIL_ID").isActive("Y").build()
        );
        when(configMapper.selectActiveRules()).thenReturn(entities);

        List<ReplicationRule> rules = service.getReplicationRules("C001");

        assertThat(rules).hasSize(3);

        // 순서 검증
        assertThat(rules).extracting(ReplicationRule::getReplicationOrder)
                .containsExactly(1, 2, 3);

        // 부모-자식 관계 체인 검증: CONTRACT -> CONTRACT_DETAIL -> BILLING_ITEM
        assertThat(rules.get(0).getParentTable()).isNull();
        assertThat(rules.get(1).getParentTable()).isEqualTo("CONTRACT");
        assertThat(rules.get(2).getParentTable()).isEqualTo("CONTRACT_DETAIL");

        // 필터 조건 검증
        assertThat(rules.get(0).getFilterCondition()).isNull();
        assertThat(rules.get(1).getFilterCondition()).isEqualTo("STATUS = 'ACTIVE'");
        assertThat(rules.get(2).getFilterCondition()).isEqualTo("AMOUNT > 0");

        // PK 매핑 검증
        assertThat(rules.get(2).getPkColumns()).isEqualTo("ITEM_ID,CONTRACT_ID");
    }

    @Test
    @DisplayName("saveReplicationRule: 연관 테이블 관계가 포함된 규칙을 저장한다")
    void saveReplicationRule_savesRuleWithParentRelationship() {
        List<ReplicationConfigEntity> existing = List.of(
                createEntity(1L, "CONTRACT", 1, "Y"));
        when(configMapper.selectAll()).thenReturn(existing);

        ReplicationRule rule = ReplicationRule.builder()
                .tableName("CONTRACT_DETAIL").replicationOrder(2)
                .pkColumns("DETAIL_ID").parentTable("CONTRACT")
                .parentFkColumn("CONTRACT_ID").active(true).build();

        service.saveReplicationRule(rule);

        ArgumentCaptor<ReplicationConfigEntity> captor =
                ArgumentCaptor.forClass(ReplicationConfigEntity.class);
        verify(configMapper).insert(captor.capture());
        ReplicationConfigEntity saved = captor.getValue();
        assertThat(saved.getParentTable()).isEqualTo("CONTRACT");
        assertThat(saved.getParentFkColumn()).isEqualTo("CONTRACT_ID");
        assertThat(saved.getReplOrder()).isEqualTo(2);
    }

    @Test
    @DisplayName("saveReplicationRule: 필터 조건이 포함된 규칙을 저장한다")
    void saveReplicationRule_savesRuleWithFilterCondition() {
        when(configMapper.selectAll()).thenReturn(List.of());

        ReplicationRule rule = ReplicationRule.builder()
                .tableName("CONTRACT").replicationOrder(1)
                .filterCondition("STATUS = 'ACTIVE'")
                .pkColumns("CONTRACT_ID").active(true).build();

        service.saveReplicationRule(rule);

        ArgumentCaptor<ReplicationConfigEntity> captor =
                ArgumentCaptor.forClass(ReplicationConfigEntity.class);
        verify(configMapper).insert(captor.capture());
        assertThat(captor.getValue().getFilterCondition()).isEqualTo("STATUS = 'ACTIVE'");
    }

    // ── getChangeHistory ──

    @Test
    @DisplayName("getChangeHistory: 테이블명으로 변경 이력을 조회한다")
    void getChangeHistory_returnsHistoryByTableName() {
        List<ReplicationConfigHistoryEntity> entities = List.of(
                ReplicationConfigHistoryEntity.builder()
                        .historyId(1L).configId(1L).changeType("INSERT")
                        .afterValue("{\"tableName\":\"CONTRACT\"}")
                        .changedBy("ADMIN").changedAt(LocalDateTime.now()).build()
        );
        when(historyMapper.selectByTableName("CONTRACT")).thenReturn(entities);

        List<ConfigChangeHistory> history = service.getChangeHistory("CONTRACT");

        assertThat(history).hasSize(1);
        assertThat(history.get(0).getChangeType()).isEqualTo("INSERT");
        assertThat(history.get(0).getChangedBy()).isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("getChangeHistory: 이력이 없으면 빈 리스트를 반환한다")
    void getChangeHistory_returnsEmptyWhenNoHistory() {
        when(historyMapper.selectByTableName("UNKNOWN")).thenReturn(List.of());

        List<ConfigChangeHistory> history = service.getChangeHistory("UNKNOWN");

        assertThat(history).isEmpty();
    }

    // ── 헬퍼 메서드 ──

    private ReplicationConfigEntity createEntity(Long id, String tableName, int order, String active) {
        return ReplicationConfigEntity.builder()
                .configId(id).tableName(tableName).replOrder(order)
                .pkColumns("ID").isActive(active).build();
    }

    private ReplicationConfigEntity createEntityWithParent(Long id, String tableName, int order,
                                                           String active, String parentTable) {
        return ReplicationConfigEntity.builder()
                .configId(id).tableName(tableName).replOrder(order)
                .pkColumns("ID").parentTable(parentTable).parentFkColumn("FK_ID")
                .isActive(active).build();
    }
}
