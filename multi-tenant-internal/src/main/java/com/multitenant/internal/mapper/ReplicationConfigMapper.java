package com.multitenant.internal.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.multitenant.internal.entity.ReplicationConfigEntity;

/**
 * 복제 규칙 설정 매퍼.
 * <p>REPL_CONFIG 테이블에 대한 CRUD 및 조회 기능을 제공한다.</p>
 */
@Mapper
public interface ReplicationConfigMapper {

    /**
     * 모든 복제 설정을 조회한다.
     *
     * @return 전체 복제 설정 목록
     */
    List<ReplicationConfigEntity> selectAll();

    /**
     * 설정 ID로 복제 설정을 조회한다.
     *
     * @param configId 설정 ID
     * @return 복제 설정 엔티티
     */
    ReplicationConfigEntity selectById(@Param("configId") Long configId);

    /**
     * 활성 상태인 복제 규칙만 조회한다.
     *
     * @return 활성 복제 규칙 목록
     */
    List<ReplicationConfigEntity> selectActiveRules();

    /**
     * 복제 설정을 등록한다.
     *
     * @param entity 복제 설정 엔티티
     */
    void insert(ReplicationConfigEntity entity);

    /**
     * 복제 설정을 수정한다.
     *
     * @param entity 복제 설정 엔티티
     */
    void update(ReplicationConfigEntity entity);

    /**
     * 설정 ID로 복제 설정을 삭제한다.
     *
     * @param configId 설정 ID
     */
    void deleteById(@Param("configId") Long configId);
}
