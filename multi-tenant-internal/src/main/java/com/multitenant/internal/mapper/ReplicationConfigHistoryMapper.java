package com.multitenant.internal.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.multitenant.internal.entity.ReplicationConfigHistoryEntity;

/**
 * 복제 설정 변경 이력 매퍼.
 * <p>REPL_CONFIG_HISTORY 테이블에 대한 조회 및 등록 기능을 제공한다.</p>
 */
@Mapper
public interface ReplicationConfigHistoryMapper {

    /**
     * 설정 ID로 변경 이력을 조회한다.
     *
     * @param configId 설정 ID
     * @return 변경 이력 목록
     */
    List<ReplicationConfigHistoryEntity> selectByConfigId(@Param("configId") Long configId);

    /**
     * 테이블명으로 변경 이력을 조회한다.
     *
     * @param tableName 테이블명
     * @return 변경 이력 목록
     */
    List<ReplicationConfigHistoryEntity> selectByTableName(@Param("tableName") String tableName);

    /**
     * 변경 이력을 등록한다.
     *
     * @param entity 변경 이력 엔티티
     */
    void insert(ReplicationConfigHistoryEntity entity);
}
