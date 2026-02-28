package com.multitenant.internal.datasource;

/**
 * ThreadLocal 기반 현재 테넌트 ID 관리 유틸리티.
 *
 * <p>요청 처리 시 현재 스레드에 바인딩된 테넌트 ID를 설정/조회/해제한다.
 * {@link TenantDataSourceRouter}에서 DataSource 라우팅 키로 사용된다.</p>
 *
 * <p>사용 후 반드시 {@link #clear()}를 호출하여 ThreadLocal 누수를 방지해야 한다.</p>
 */
public final class TenantContext {

    private static final ThreadLocal<String> currentTenant = new ThreadLocal<>();

    private TenantContext() {
        // 유틸리티 클래스 인스턴스화 방지
    }

    /**
     * 현재 스레드의 테넌트 ID를 설정한다.
     *
     * @param tenantId 테넌트 식별자 (예: "tenantA", "tenantB")
     */
    public static void setCurrentTenant(String tenantId) {
        currentTenant.set(tenantId);
    }

    /**
     * 현재 스레드에 바인딩된 테넌트 ID를 반환한다.
     *
     * @return 현재 테넌트 ID, 설정되지 않은 경우 {@code null}
     */
    public static String getCurrentTenant() {
        return currentTenant.get();
    }

    /**
     * 현재 스레드의 테넌트 ID를 해제한다.
     * 요청 처리 완료 후 반드시 호출하여 ThreadLocal 누수를 방지해야 한다.
     */
    public static void clear() {
        currentTenant.remove();
    }
}
