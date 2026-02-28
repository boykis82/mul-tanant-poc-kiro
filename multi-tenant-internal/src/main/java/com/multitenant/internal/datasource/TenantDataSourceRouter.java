package com.multitenant.internal.datasource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

/**
 * 테넌트 ID 기반 DataSource 동적 라우팅을 수행하는 라우터.
 *
 * <p>{@link AbstractRoutingDataSource}를 확장하여 {@link TenantContext}에 설정된
 * 현재 테넌트 ID를 lookup key로 사용한다. 테넌트별 DB 접속 계정이 다른 환경에서
 * 요청 단위로 적절한 DataSource를 선택한다.</p>
 *
 * <p>등록된 테넌트 DataSource 맵은 {@link MultiTenantDataSourceConfig}에서 구성한다.</p>
 */
public class TenantDataSourceRouter extends AbstractRoutingDataSource {

    /**
     * 현재 스레드의 테넌트 ID를 DataSource lookup key로 반환한다.
     *
     * @return 현재 테넌트 ID, 설정되지 않은 경우 {@code null} (기본 DataSource 사용)
     */
    @Override
    protected Object determineCurrentLookupKey() {
        return TenantContext.getCurrentTenant();
    }
}
