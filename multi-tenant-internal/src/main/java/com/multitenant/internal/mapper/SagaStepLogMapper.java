package com.multitenant.internal.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.multitenant.internal.entity.SagaStepLogEntity;

/**
 * SAGA Step 실행 이력 매퍼.
 * <p>SAGA_STEP_LOG 테이블에 대한 조회, 등록, 상태 갱신 기능을 제공한다.</p>
 */
@Mapper
public interface SagaStepLogMapper {

    /**
     * SAGA ID로 Step 이력을 조회한다.
     *
     * @param sagaId SAGA ID
     * @return Step 이력 목록
     */
    List<SagaStepLogEntity> selectBySagaId(@Param("sagaId") String sagaId);

    /**
     * Step 이력을 등록한다.
     *
     * @param entity Step 이력 엔티티
     */
    void insert(SagaStepLogEntity entity);

    /**
     * Step 상태를 갱신한다.
     *
     * @param stepLogId    Step 로그 ID
     * @param status       변경할 상태
     * @param retryCount   재시도 횟수
     * @param errorMessage 오류 메시지 (없으면 null)
     */
    void updateStatus(@Param("stepLogId") Long stepLogId,
                      @Param("status") String status,
                      @Param("retryCount") int retryCount,
                      @Param("errorMessage") String errorMessage);
}
