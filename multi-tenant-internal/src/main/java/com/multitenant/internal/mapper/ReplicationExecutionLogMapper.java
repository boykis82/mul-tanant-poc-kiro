package com.multitenant.internal.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.multitenant.internal.entity.ReplicationExecutionLogEntity;

/**
 * 복제/삭제 실행 이력 매퍼.
 * <p>REPL_EXECUTION_LOG 테이블에 대한 조회, 등록, 상태 갱신 기능을 제공한다.</p>
 */
@Mapper
public interface ReplicationExecutionLogMapper {

    /**
     * SAGA ID로 실행 이력을 조회한다.
     *
     * @param sagaId SAGA ID
     * @return 실행 이력 목록
     */
    List<ReplicationExecutionLogEntity> selectBySagaId(@Param("sagaId") String sagaId);

    /**
     * 계약 ID로 실행 이력을 조회한다.
     *
     * @param contractId 계약 ID
     * @return 실행 이력 목록
     */
    List<ReplicationExecutionLogEntity> selectByContractId(@Param("contractId") String contractId);

    /**
     * 실행 이력을 등록한다.
     *
     * @param entity 실행 이력 엔티티
     */
    void insert(ReplicationExecutionLogEntity entity);

    /**
     * 실행 이력 상태를 갱신한다.
     *
     * @param executionId  실행 ID
     * @param status       변경할 상태
     * @param recordCount  처리 건수
     * @param errorMessage 오류 메시지 (없으면 null)
     */
    void updateStatus(@Param("executionId") Long executionId,
                      @Param("status") String status,
                      @Param("recordCount") int recordCount,
                      @Param("errorMessage") String errorMessage);
}
