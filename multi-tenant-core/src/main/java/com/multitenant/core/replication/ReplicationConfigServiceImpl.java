package com.multitenant.core.replication;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import com.multitenant.api.model.ConfigChangeHistory;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.ValidationResult;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.entity.ReplicationConfigEntity;
import com.multitenant.internal.entity.ReplicationConfigHistoryEntity;
import com.multitenant.internal.mapper.ReplicationConfigHistoryMapper;
import com.multitenant.internal.mapper.ReplicationConfigMapper;

/**
 * 복제 설정 관리 서비스 구현체.
 * <p>
 * 복제 대상 테이블 목록과 복제 규칙을 DB 기반으로 관리하며,
 * 캐시를 통해 성능을 최적화하고 설정 변경 이력을 자동 기록한다.
 * </p>
 */
public class ReplicationConfigServiceImpl implements ReplicationConfigService {

    private final ReplicationConfigMapper configMapper;
    private final ReplicationConfigHistoryMapper historyMapper;

    /** 활성 규칙 캐시 */
    private volatile List<ReplicationRule> cachedRules;

    public ReplicationConfigServiceImpl(ReplicationConfigMapper configMapper,
                                        ReplicationConfigHistoryMapper historyMapper) {
        this.configMapper = configMapper;
        this.historyMapper = historyMapper;
    }

    @Override
    public List<ReplicationRule> getReplicationRules(String contractId) {
        if (cachedRules == null) {
            List<ReplicationConfigEntity> entities = configMapper.selectActiveRules();
            cachedRules = entities.stream()
                    .map(this::toRule)
                    .toList();
        }
        return cachedRules;
    }

    @Override
    public void saveReplicationRule(ReplicationRule rule) {
        ValidationResult validation = validateConfig(rule);
        if (!validation.isValid()) {
            throw new IllegalArgumentException(
                    "설정 유효성 검증 실패: " + String.join(", ", validation.getErrors()));
        }

        ReplicationConfigEntity entity = toEntity(rule);

        if (rule.getConfigId() != null && configMapper.selectById(rule.getConfigId()) != null) {
            // UPDATE
            ReplicationConfigEntity before = configMapper.selectById(rule.getConfigId());
            configMapper.update(entity);
            recordHistory(rule.getConfigId(), "UPDATE", toJson(before), toJson(entity));
        } else {
            // INSERT
            configMapper.insert(entity);
            recordHistory(entity.getConfigId(), "INSERT", null, toJson(entity));
        }

        // 캐시 무효화
        cachedRules = null;
    }

    @Override
    public ValidationResult validateConfig(ReplicationRule rule) {
        List<String> errors = new ArrayList<>();
        List<ReplicationConfigEntity> allConfigs = configMapper.selectAll();

        // 테이블명 필수 검증
        if (rule.getTableName() == null || rule.getTableName().isBlank()) {
            errors.add("테이블명은 필수입니다");
        }

        // 복제 순서 양수 검증
        if (rule.getReplicationOrder() <= 0) {
            errors.add("복제 순서는 양수여야 합니다");
        }

        // PK 컬럼 필수 검증
        if (rule.getPkColumns() == null || rule.getPkColumns().isBlank()) {
            errors.add("PK 컬럼은 필수입니다");
        }

        // 중복 순서 검증
        for (ReplicationConfigEntity existing : allConfigs) {
            if (existing.getReplOrder() == rule.getReplicationOrder()
                    && !existing.getConfigId().equals(rule.getConfigId())) {
                errors.add("복제 순서 " + rule.getReplicationOrder() + "은(는) 이미 사용 중입니다");
                break;
            }
        }

        // 부모 테이블 관련 검증
        if (rule.getParentTable() != null && !rule.getParentTable().isBlank()) {
            // 자기 참조 순환 검증
            if (rule.getParentTable().equals(rule.getTableName())) {
                errors.add("순환 참조가 감지되었습니다: " + rule.getTableName() + " -> " + rule.getParentTable());
            } else {
                // 부모 테이블 존재 여부 검증
                boolean parentExists = allConfigs.stream()
                        .anyMatch(c -> c.getTableName().equals(rule.getParentTable()));
                if (!parentExists) {
                    errors.add("부모 테이블 '" + rule.getParentTable() + "'이(가) 복제 설정에 존재하지 않습니다");
                } else {
                    // 간접 순환 참조 검증
                    if (hasCircularReference(rule, allConfigs)) {
                        errors.add("순환 참조가 감지되었습니다: " + rule.getTableName() + "의 부모 체인에 순환이 존재합니다");
                    }
                }
            }

            // FK 컬럼 필수 검증
            if (rule.getParentFkColumn() == null || rule.getParentFkColumn().isBlank()) {
                errors.add("부모 테이블이 지정된 경우 FK 컬럼은 필수입니다");
            }
        }

        return ValidationResult.builder()
                .valid(errors.isEmpty())
                .errors(errors)
                .build();
    }

    @Override
    public List<ConfigChangeHistory> getChangeHistory(String tableName) {
        List<ReplicationConfigHistoryEntity> entities = historyMapper.selectByTableName(tableName);
        return entities.stream()
                .map(this::toChangeHistory)
                .toList();
    }

    // ── 내부 헬퍼 메서드 ──

    private boolean hasCircularReference(ReplicationRule rule, List<ReplicationConfigEntity> allConfigs) {
        Set<String> visited = new HashSet<>();
        visited.add(rule.getTableName());

        // 기존 설정에서 현재 규칙의 configId에 해당하는 항목을 새 규칙으로 대체하여 검증
        String currentParent = rule.getParentTable();
        while (currentParent != null && !currentParent.isBlank()) {
            if (visited.contains(currentParent)) {
                return true;
            }
            visited.add(currentParent);

            // 현재 부모의 부모를 찾기
            String parent = currentParent;
            String nextParent = null;

            // 현재 규칙이 이 부모 테이블을 업데이트하는 경우
            if (parent.equals(rule.getTableName())) {
                nextParent = rule.getParentTable();
            } else {
                for (ReplicationConfigEntity config : allConfigs) {
                    if (config.getTableName().equals(parent)) {
                        // 이 config가 현재 수정 중인 규칙이면 새 부모를 사용
                        if (config.getConfigId() != null && config.getConfigId().equals(rule.getConfigId())) {
                            nextParent = rule.getParentTable();
                        } else {
                            nextParent = config.getParentTable();
                        }
                        break;
                    }
                }
            }
            currentParent = nextParent;
        }
        return false;
    }

    private void recordHistory(Long configId, String changeType, String beforeValue, String afterValue) {
        ReplicationConfigHistoryEntity history = ReplicationConfigHistoryEntity.builder()
                .configId(configId)
                .changeType(changeType)
                .beforeValue(beforeValue)
                .afterValue(afterValue)
                .changedBy("SYSTEM")
                .changedAt(LocalDateTime.now())
                .build();
        historyMapper.insert(history);
    }

    private String toJson(ReplicationConfigEntity entity) {
        if (entity == null) return null;
        return "{\"configId\":" + entity.getConfigId()
                + ",\"tableName\":\"" + entity.getTableName() + "\""
                + ",\"replOrder\":" + entity.getReplOrder()
                + ",\"pkColumns\":\"" + entity.getPkColumns() + "\""
                + ",\"isActive\":\"" + entity.getIsActive() + "\""
                + (entity.getFilterCondition() != null ? ",\"filterCondition\":\"" + entity.getFilterCondition() + "\"" : "")
                + (entity.getParentTable() != null ? ",\"parentTable\":\"" + entity.getParentTable() + "\"" : "")
                + (entity.getParentFkColumn() != null ? ",\"parentFkColumn\":\"" + entity.getParentFkColumn() + "\"" : "")
                + "}";
    }

    private ReplicationRule toRule(ReplicationConfigEntity entity) {
        return ReplicationRule.builder()
                .configId(entity.getConfigId())
                .tableName(entity.getTableName())
                .replicationOrder(entity.getReplOrder())
                .filterCondition(entity.getFilterCondition())
                .pkColumns(entity.getPkColumns())
                .parentTable(entity.getParentTable())
                .parentFkColumn(entity.getParentFkColumn())
                .active("Y".equals(entity.getIsActive()))
                .build();
    }

    private ReplicationConfigEntity toEntity(ReplicationRule rule) {
        return ReplicationConfigEntity.builder()
                .configId(rule.getConfigId())
                .tableName(rule.getTableName())
                .replOrder(rule.getReplicationOrder())
                .filterCondition(rule.getFilterCondition())
                .pkColumns(rule.getPkColumns())
                .parentTable(rule.getParentTable())
                .parentFkColumn(rule.getParentFkColumn())
                .isActive(rule.isActive() ? "Y" : "N")
                .build();
    }

    private ConfigChangeHistory toChangeHistory(ReplicationConfigHistoryEntity entity) {
        return ConfigChangeHistory.builder()
                .historyId(entity.getHistoryId())
                .configId(entity.getConfigId())
                .changeType(entity.getChangeType())
                .beforeValue(entity.getBeforeValue())
                .afterValue(entity.getAfterValue())
                .changedBy(entity.getChangedBy())
                .changedAt(entity.getChangedAt())
                .build();
    }
}
