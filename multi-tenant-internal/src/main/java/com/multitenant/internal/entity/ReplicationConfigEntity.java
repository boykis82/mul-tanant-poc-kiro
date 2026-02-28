package com.multitenant.internal.entity;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 복제 규칙 정의 엔티티.
 * <p>REPL_CONFIG 테이블과 매핑되며, 복제 대상 테이블 및 복제 규칙을 정의한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationConfigEntity {

    /** 설정 ID (PK) */
    private Long configId;

    /** 복제 대상 테이블명 */
    private String tableName;

    /** 복제 순서 (삭제 시 역순) */
    private int replOrder;

    /** 필터 조건 (WHERE절) */
    private String filterCondition;

    /** PK 컬럼 목록 (콤마 구분) */
    private String pkColumns;

    /** 부모 테이블명 (참조 관계) */
    private String parentTable;

    /** 부모 테이블 FK 컬럼 */
    private String parentFkColumn;

    /** 활성 여부 ('Y' / 'N') */
    private String isActive;

    /** 생성 일시 */
    private LocalDateTime createdAt;

    /** 수정 일시 */
    private LocalDateTime updatedAt;
}
