package com.multitenant.internal.notification;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 수동 복구 필요 알림 정보.
 * <p>운영자에게 전달할 복구 관련 정보를 담는다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ManualRecoveryNotification {

    /** SAGA 트랜잭션 ID */
    private String sagaId;

    /** 트랜잭션 유형 (CROSS_TENANT, COMMON_SCHEMA 등) */
    private String transactionType;

    /** 원본 테넌트 */
    private String sourceTenant;

    /** 대상 테넌트 */
    private String targetTenant;

    /** 계약 ID */
    private String contractId;

    /** 보상 실패한 Step 이름 */
    private String failedStepName;

    /** 오류 메시지 */
    private String errorMessage;

    /** 알림 발생 시각 */
    private LocalDateTime occurredAt;
}
