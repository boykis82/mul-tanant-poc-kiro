package com.multitenant.internal.saga;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 재시도 정책.
 * <p>REST API 호출 등 외부 호출 시 재시도 횟수와 간격을 정의한다.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RetryPolicy {

    /** 최대 재시도 횟수 (기본값: 3) */
    @Builder.Default
    private int maxRetries = 3;

    /** 재시도 간격 (밀리초, 기본값: 1000ms) */
    @Builder.Default
    private long retryDelayMillis = 1000L;

    /** 재시도 가능 여부 */
    @Builder.Default
    private boolean retryEnabled = true;

    /**
     * 기본 재시도 정책을 반환한다 (최대 3회, 1초 간격).
     */
    public static RetryPolicy defaultPolicy() {
        return RetryPolicy.builder().build();
    }

    /**
     * 재시도 없는 정책을 반환한다.
     */
    public static RetryPolicy noRetry() {
        return RetryPolicy.builder()
                .maxRetries(0)
                .retryEnabled(false)
                .build();
    }
}
