package com.multitenant.internal.saga;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.StepResult;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.internal.entity.SagaStepLogEntity;
import com.multitenant.internal.entity.SagaTransactionEntity;
import com.multitenant.internal.mapper.SagaStepLogMapper;
import com.multitenant.internal.mapper.SagaTransactionMapper;
import com.multitenant.internal.notification.ManualRecoveryNotification;
import com.multitenant.internal.notification.OperatorNotificationService;

import lombok.RequiredArgsConstructor;

/**
 * SAGA 실행 엔진 구현체.
 * <p>Orchestration 기반 SAGA 패턴을 구현한다.</p>
 */
@Component
@RequiredArgsConstructor
public class SagaManagerImpl implements SagaManager {

    private static final Logger log = LoggerFactory.getLogger(SagaManagerImpl.class);

    /** 보상 트랜잭션 최대 재시도 횟수 */
    private static final int MAX_COMPENSATION_RETRIES = 3;

    private final SagaTransactionMapper sagaTransactionMapper;
    private final SagaStepLogMapper sagaStepLogMapper;
    private final OperatorNotificationService operatorNotificationService;

    @Override
    public SagaResult execute(SagaDefinition definition) {
        String sagaId = definition.getSagaId() != null
                ? definition.getSagaId()
                : UUID.randomUUID().toString();
        definition.setSagaId(sagaId);

        List<StepResult> stepResults = new ArrayList<>();
        List<SagaStep> completedSteps = new ArrayList<>();
        List<SagaStepLogEntity> stepLogEntities = new ArrayList<>();

        // 1. SAGA 트랜잭션 시작 기록 (STARTED)
        recordTransactionStart(definition);

        // 2. 상태를 IN_PROGRESS로 전환
        updateTransactionStatus(sagaId, SagaStatus.IN_PROGRESS, null);

        try {
            // 3. Step 순서대로 실행
            List<SagaStep> steps = definition.getSteps();
            for (int i = 0; i < steps.size(); i++) {
                SagaStep step = steps.get(i);
                int stepOrder = i + 1;

                // Step 로그 기록 (PENDING → EXECUTING)
                SagaStepLogEntity stepLog = recordStepStart(sagaId, step, stepOrder);
                stepLogEntities.add(stepLog);

                try {
                    Map<String, Object> result = executeStepWithRetry(step, stepLog);
                    // Step 성공
                    updateStepStatus(stepLog, "SUCCESS", 0, null);
                    completedSteps.add(step);
                    stepResults.add(buildStepResult(step, "SUCCESS", null));
                    log.info("SAGA [{}] Step [{}] 성공", sagaId, step.getStepName());

                } catch (Exception e) {
                    // Step 실패
                    updateStepStatus(stepLog, "FAILED", stepLog.getRetryCount(), e.getMessage());
                    stepResults.add(buildStepResult(step, "FAILED", e.getMessage()));
                    log.error("SAGA [{}] Step [{}] 실패: {}", sagaId, step.getStepName(), e.getMessage());

                    // 4. 보상 트랜잭션 실행
                    SagaStatus compensationResult = executeCompensation(
                            sagaId, completedSteps, stepLogEntities, stepResults);

                    String errorMsg = "Step [" + step.getStepName() + "] 실패: " + e.getMessage();
                    updateTransactionStatus(sagaId, compensationResult, errorMsg);

                    // 5. 수동복구필요 상태 전환 시 운영자 알림 발송
                    if (compensationResult == SagaStatus.MANUAL_RECOVERY_REQUIRED) {
                        sendManualRecoveryNotification(definition, step.getStepName(), errorMsg);
                    }

                    return SagaResult.builder()
                            .sagaId(sagaId)
                            .status(compensationResult)
                            .stepResults(stepResults)
                            .errorMessage(errorMsg)
                            .build();
                }
            }

            // 5. 모든 Step 성공
            updateTransactionStatus(sagaId, SagaStatus.SUCCESS, null);
            log.info("SAGA [{}] 성공 완료", sagaId);

            return SagaResult.builder()
                    .sagaId(sagaId)
                    .status(SagaStatus.SUCCESS)
                    .stepResults(stepResults)
                    .build();

        } catch (Exception e) {
            log.error("SAGA [{}] 예기치 않은 오류: {}", sagaId, e.getMessage(), e);
            updateTransactionStatus(sagaId, SagaStatus.FAILED, e.getMessage());

            return SagaResult.builder()
                    .sagaId(sagaId)
                    .status(SagaStatus.FAILED)
                    .stepResults(stepResults)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    @Override
    public SagaStatus getStatus(String sagaId) {
        SagaTransactionEntity entity = sagaTransactionMapper.selectById(sagaId);
        if (entity == null) {
            return null;
        }
        return SagaStatus.valueOf(entity.getStatus());
    }

    /**
     * RetryPolicy에 따라 Step을 실행한다.
     */
    private Map<String, Object> executeStepWithRetry(SagaStep step, SagaStepLogEntity stepLog)
            throws Exception {
        RetryPolicy retryPolicy = step.getRetryPolicy();
        int maxRetries = (retryPolicy != null && retryPolicy.isRetryEnabled())
                ? retryPolicy.getMaxRetries()
                : 0;
        long retryDelay = (retryPolicy != null) ? retryPolicy.getRetryDelayMillis() : 0;

        Exception lastException = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                updateStepStatus(stepLog, "EXECUTING", attempt, null);
                return step.getAction().execute(step.getParameters());
            } catch (Exception e) {
                lastException = e;
                stepLog.setRetryCount(attempt + 1);
                log.warn("SAGA Step [{}] 실행 실패 (시도 {}/{}): {}",
                        step.getStepName(), attempt + 1, maxRetries + 1, e.getMessage());

                if (attempt < maxRetries) {
                    sleepQuietly(retryDelay);
                }
            }
        }

        throw lastException;
    }

    /**
     * 이미 완료된 Step의 역순으로 보상 트랜잭션을 실행한다.
     */
    private SagaStatus executeCompensation(String sagaId, List<SagaStep> completedSteps,
                                            List<SagaStepLogEntity> stepLogEntities,
                                            List<StepResult> stepResults) {
        log.info("SAGA [{}] 보상 트랜잭션 시작 (완료된 Step: {}개)", sagaId, completedSteps.size());

        boolean allCompensated = true;

        // 역순으로 보상 실행
        for (int i = completedSteps.size() - 1; i >= 0; i--) {
            SagaStep step = completedSteps.get(i);
            SagaStepLogEntity stepLog = stepLogEntities.get(i);

            if (step.getCompensationAction() == null) {
                log.warn("SAGA [{}] Step [{}] 보상 액션이 정의되지 않음, 건너뜀",
                        sagaId, step.getStepName());
                continue;
            }

            boolean compensated = executeCompensationWithRetry(sagaId, step, stepLog, stepResults);
            if (!compensated) {
                allCompensated = false;
                // 보상 실패 시 MANUAL_RECOVERY_REQUIRED로 즉시 전환
                log.error("SAGA [{}] Step [{}] 보상 트랜잭션 {}회 연속 실패 → MANUAL_RECOVERY_REQUIRED",
                        sagaId, step.getStepName(), MAX_COMPENSATION_RETRIES);
                return SagaStatus.MANUAL_RECOVERY_REQUIRED;
            }
        }

        return allCompensated ? SagaStatus.COMPENSATED : SagaStatus.MANUAL_RECOVERY_REQUIRED;
    }

    /**
     * 보상 트랜잭션을 최대 3회 재시도한다.
     */
    private boolean executeCompensationWithRetry(String sagaId, SagaStep step,
                                                  SagaStepLogEntity stepLog,
                                                  List<StepResult> stepResults) {
        updateStepStatus(stepLog, "COMPENSATING", 0, null);

        for (int attempt = 1; attempt <= MAX_COMPENSATION_RETRIES; attempt++) {
            try {
                step.getCompensationAction().execute(step.getParameters());
                updateStepStatus(stepLog, "COMPENSATED", 0, null);
                // 기존 StepResult 업데이트
                updateStepResultStatus(stepResults, step.getStepName(), "COMPENSATED");
                log.info("SAGA [{}] Step [{}] 보상 성공 (시도 {}/{})",
                        sagaId, step.getStepName(), attempt, MAX_COMPENSATION_RETRIES);
                return true;
            } catch (Exception e) {
                log.warn("SAGA [{}] Step [{}] 보상 실패 (시도 {}/{}): {}",
                        sagaId, step.getStepName(), attempt, MAX_COMPENSATION_RETRIES, e.getMessage());

                if (attempt == MAX_COMPENSATION_RETRIES) {
                    updateStepStatus(stepLog, "COMPENSATION_FAILED", attempt, e.getMessage());
                    updateStepResultStatus(stepResults, step.getStepName(), "COMPENSATION_FAILED");
                }
            }
        }

        return false;
    }

    // ── 상태 기록 메서드 ──

    private void recordTransactionStart(SagaDefinition definition) {
        SagaTransactionEntity entity = SagaTransactionEntity.builder()
                .sagaId(definition.getSagaId())
                .transactionType(definition.getTransactionType())
                .status(SagaStatus.STARTED.name())
                .sourceTenant(definition.getSourceTenant())
                .targetTenant(definition.getTargetTenant())
                .contractId(definition.getContractId())
                .startedAt(LocalDateTime.now())
                .build();
        sagaTransactionMapper.insert(entity);
        log.info("SAGA [{}] 트랜잭션 시작 기록 (유형: {})", definition.getSagaId(), definition.getTransactionType());
    }

    private void updateTransactionStatus(String sagaId, SagaStatus status, String errorMessage) {
        sagaTransactionMapper.updateStatus(sagaId, status.name(), errorMessage);
        log.debug("SAGA [{}] 상태 변경: {}", sagaId, status);
    }

    private SagaStepLogEntity recordStepStart(String sagaId, SagaStep step, int stepOrder) {
        SagaStepLogEntity entity = SagaStepLogEntity.builder()
                .stepLogId(generateStepLogId())
                .sagaId(sagaId)
                .stepName(step.getStepName())
                .stepOrder(stepOrder)
                .targetTenant(step.getTargetTenant())
                .status("PENDING")
                .retryCount(0)
                .startedAt(LocalDateTime.now())
                .build();
        sagaStepLogMapper.insert(entity);
        log.debug("SAGA [{}] Step [{}] 기록 시작 (순서: {})", sagaId, step.getStepName(), stepOrder);
        return entity;
    }

    private void updateStepStatus(SagaStepLogEntity stepLog, String status,
                                   int retryCount, String errorMessage) {
        stepLog.setStatus(status);
        stepLog.setRetryCount(retryCount);
        stepLog.setErrorMessage(errorMessage);
        sagaStepLogMapper.updateStatus(stepLog.getStepLogId(), status, retryCount, errorMessage);
    }

    // ── 유틸리티 메서드 ──

    /**
     * 수동복구필요 상태 전환 시 운영자에게 알림을 발송한다.
     */
    private void sendManualRecoveryNotification(SagaDefinition definition,
                                                 String failedStepName,
                                                 String errorMessage) {
        try {
            ManualRecoveryNotification notification = ManualRecoveryNotification.builder()
                    .sagaId(definition.getSagaId())
                    .transactionType(definition.getTransactionType())
                    .sourceTenant(definition.getSourceTenant())
                    .targetTenant(definition.getTargetTenant())
                    .contractId(definition.getContractId())
                    .failedStepName(failedStepName)
                    .errorMessage(errorMessage)
                    .occurredAt(LocalDateTime.now())
                    .build();
            operatorNotificationService.notifyManualRecoveryRequired(notification);
        } catch (Exception e) {
            log.error("SAGA [{}] 운영자 알림 발송 실패: {}", definition.getSagaId(), e.getMessage(), e);
        }
    }

    private StepResult buildStepResult(SagaStep step, String status, String errorMessage) {
        return StepResult.builder()
                .stepName(step.getStepName())
                .targetTenant(step.getTargetTenant())
                .status(status)
                .errorMessage(errorMessage)
                .build();
    }

    private void updateStepResultStatus(List<StepResult> stepResults, String stepName, String status) {
        stepResults.stream()
                .filter(r -> r.getStepName().equals(stepName))
                .findFirst()
                .ifPresent(r -> r.setStatus(status));
    }

    private long generateStepLogId() {
        return System.nanoTime();
    }

    private void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
