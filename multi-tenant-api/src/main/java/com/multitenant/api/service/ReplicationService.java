package com.multitenant.api.service;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;

/**
 * 테넌트 간 데이터 복제 서비스 인터페이스.
 * <p>
 * 업무처리동의 시 원본 테넌트의 계약 정보와 파생 데이터를 대상 테넌트로 복제하고,
 * 업무처리동의 철회 시 대상 테넌트의 복제 데이터를 삭제하는 기능을 제공한다.
 * </p>
 *
 * @see ReplicationRequest
 * @see ReplicationDeleteRequest
 * @see ReplicationResult
 */
public interface ReplicationService {

    /**
     * 업무처리동의 시 원본 테넌트 데이터를 대상 테넌트로 복제한다.
     * <p>
     * Replication Config에 정의된 테이블 목록과 순서에 따라 원본 테넌트의 계약 정보 및
     * 파생 데이터를 대상 테넌트 스키마로 복제한다. 복제 시 참조 무결성을 유지하며,
     * 오류 발생 시 이미 복제된 데이터를 롤백한다.
     * </p>
     *
     * @param request 복제 요청 정보 (원본 테넌트, 대상 테넌트, 계약 ID, 동의 유형)
     * @return 복제 결과 (성공/실패, 복제 건수, 대상 테이블 목록)
     */
    ReplicationResult replicate(ReplicationRequest request);

    /**
     * 업무처리동의 철회 시 대상 테넌트의 복제 데이터를 삭제한다.
     * <p>
     * 삭제 전 활성 업무 참조를 검증하며, 참조 중인 업무가 존재하면 삭제를 거부한다.
     * Replication Config에 정의된 테이블 목록의 역순으로 삭제를 수행하여 참조 무결성을 유지한다.
     * 오류 발생 시 이미 삭제된 데이터를 롤백한다.
     * </p>
     *
     * @param request 삭제 요청 정보 (원본 테넌트, 대상 테넌트, 계약 ID)
     * @return 삭제 결과 (성공/실패, 삭제 건수, 대상 테이블 목록)
     */
    ReplicationResult deleteReplicated(ReplicationDeleteRequest request);
}
