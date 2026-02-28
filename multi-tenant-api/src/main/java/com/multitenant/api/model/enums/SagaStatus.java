package com.multitenant.api.model.enums;

public enum SagaStatus {
    STARTED,
    IN_PROGRESS,
    SUCCESS,
    FAILED,
    COMPENSATED,
    MANUAL_RECOVERY_REQUIRED
}
