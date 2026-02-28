package com.multitenant.internal.notification;

/**
 * 운영자 알림 발송 서비스 인터페이스.
 * <p>수동복구필요(MANUAL_RECOVERY_REQUIRED) 상태 전환 시 운영자에게 알림을 발송하고,
 * 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터)를 제공한다.</p>
 *
 * @see com.multitenant.internal.saga.SagaManagerImpl
 */
public interface OperatorNotificationService {

    /**
     * 수동 복구 필요 알림을 운영자에게 발송한다.
     *
     * @param notification 알림 정보 (트랜잭션 ID, 실패 단계, 오류 메시지, 복구 정보)
     */
    void notifyManualRecoveryRequired(ManualRecoveryNotification notification);
}
