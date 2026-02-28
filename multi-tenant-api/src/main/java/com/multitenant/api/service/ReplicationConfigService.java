package com.multitenant.api.service;

import java.util.List;

import com.multitenant.api.model.ConfigChangeHistory;
import com.multitenant.api.model.ReplicationRule;
import com.multitenant.api.model.ValidationResult;

/**
 * 복제 설정 관리 서비스 인터페이스.
 * <p>
 * 복제 대상 테이블 목록과 복제 규칙을 외부 설정으로 관리한다.
 * 프로그램 변경 없이 설정 변경만으로 복제 대상 테이블을 추가/수정/삭제할 수 있으며,
 * 설정 변경 이력을 자동으로 기록한다.
 * </p>
 *
 * @see ReplicationRule
 * @see ValidationResult
 * @see ConfigChangeHistory
 */
public interface ReplicationConfigService {

    /**
     * 계약 ID 기반으로 복제 규칙 목록을 조회한다.
     * <p>
     * 캐시가 적용되어 있으며, 설정 변경 시 캐시가 자동으로 갱신된다.
     * </p>
     *
     * @param contractId 계약 ID
     * @return 해당 계약에 적용되는 복제 규칙 목록
     */
    List<ReplicationRule> getReplicationRules(String contractId);

    /**
     * 복제 규칙을 추가하거나 수정한다.
     * <p>
     * 저장 시 캐시를 갱신하고, 변경 이력을 REPL_CONFIG_HISTORY에 자동 기록한다.
     * </p>
     *
     * @param rule 저장할 복제 규칙
     */
    void saveReplicationRule(ReplicationRule rule);

    /**
     * 복제 규칙의 유효성을 검증한다.
     * <p>
     * 존재하지 않는 테이블명, 순환 참조, 중복 순서 등 유효하지 않은 설정을 검출한다.
     * 유효하지 않은 설정은 저장이 거부되며, 검증 실패 사유가 반환된다.
     * </p>
     *
     * @param rule 검증할 복제 규칙
     * @return 유효성 검증 결과 (유효 여부, 오류 목록)
     */
    ValidationResult validateConfig(ReplicationRule rule);

    /**
     * 특정 테이블에 대한 설정 변경 이력을 조회한다.
     *
     * @param tableName 조회할 테이블명
     * @return 설정 변경 이력 목록 (변경 전/후 값, 변경자, 변경 시각)
     */
    List<ConfigChangeHistory> getChangeHistory(String tableName);
}
