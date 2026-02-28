package com.multitenant.internal.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.multitenant.api.model.TransactionHistoryQuery;
import com.multitenant.internal.entity.SagaTransactionEntity;

/**
 * SAGA 트랜잭션 매퍼.
 * <p>SAGA_TRANSACTION 테이블에 대한 CRUD 및 상태 관리 기능을 제공한다.</p>
 */
@Mapper
public interface SagaTransactionMapper {

    /**
     * SAGA ID로 트랜잭션을 조회한다.
     *
     * @param sagaId SAGA ID
     * @return SAGA 트랜잭션 엔티티
     */
    SagaTransactionEntity selectById(@Param("sagaId") String sagaId);

    /**
     * 상태별 트랜잭션 목록을 조회한다.
     *
     * @param status 트랜잭션 상태
     * @return 트랜잭션 목록
     */
    List<SagaTransactionEntity> selectByStatus(@Param("status") String status);

    /**
     * 조건 기반 트랜잭션 이력을 조회한다.
     *
     * @param query 조회 조건
     * @return 트랜잭션 목록
     */
    List<SagaTransactionEntity> selectByQuery(TransactionHistoryQuery query);

    /**
     * SAGA 트랜잭션을 등록한다.
     *
     * @param entity SAGA 트랜잭션 엔티티
     */
    void insert(SagaTransactionEntity entity);

    /**
     * SAGA 트랜잭션 상태를 갱신한다.
     *
     * @param sagaId       SAGA ID
     * @param status       변경할 상태
     * @param errorMessage 오류 메시지 (없으면 null)
     */
    void updateStatus(@Param("sagaId") String sagaId,
                      @Param("status") String status,
                      @Param("errorMessage") String errorMessage);
}
