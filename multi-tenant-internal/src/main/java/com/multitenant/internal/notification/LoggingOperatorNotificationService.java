package com.multitenant.internal.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 로깅 기반 운영자 알림 서비스 구현체 (POC용).
 * <p>실제 운영 환경에서는 이메일, SMS, 메시징 시스템 등으로 대체한다.</p>
 */
@Component
public class LoggingOperatorNotificationService implements OperatorNotificationService {

    private static final Logger log = LoggerFactory.getLogger(LoggingOperatorNotificationService.class);

    @Override
    public void notifyManualRecoveryRequired(ManualRecoveryNotification notification) {
        log.error("========== [운영자 알림] 수동 복구 필요 ==========");
        log.error("  트랜잭션 ID  : {}", notification.getSagaId());
        log.error("  트랜잭션 유형 : {}", notification.getTransactionType());
        log.error("  원본 테넌트   : {}", notification.getSourceTenant());
        log.error("  대상 테넌트   : {}", notification.getTargetTenant());
        log.error("  계약 ID      : {}", notification.getContractId());
        log.error("  실패 단계     : {}", notification.getFailedStepName());
        log.error("  오류 메시지   : {}", notification.getErrorMessage());
        log.error("  발생 시각     : {}", notification.getOccurredAt());
        log.error("=================================================");
    }
}
