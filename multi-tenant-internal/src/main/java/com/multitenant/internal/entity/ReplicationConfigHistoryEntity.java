package com.multitenant.internal.entity;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 복제 설정 변경 이력 엔티티.
 * <p>REPL_CONFIG_HISTORY 테이블과 매핑되며, 설정 변경 이력을 기록한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationConfigHistoryEntity {

    /** 이력 ID (PK) */
    private Long historyId;

    /** 설정 ID (FK) */
    private Long configId;

    /** 변경 유형 (INSERT, UPDATE, DELETE) */
    private String changeType;

    /** 변경 전 값 (JSON) */
    private String beforeValue;

    /** 변경 후 값 (JSON) */
    private String afterValue;

    /** 변경자 */
    private String changedBy;

    /** 변경 일시 */
    private LocalDateTime changedAt;
}
