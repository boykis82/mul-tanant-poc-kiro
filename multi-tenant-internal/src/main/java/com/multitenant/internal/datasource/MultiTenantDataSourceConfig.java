package com.multitenant.internal.datasource;

import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 멀티테넌트 DataSource 설정.
 *
 * <p>테넌트별 DataSource와 메타 스키마 DataSource를 구성하고
 * {@link TenantDataSourceRouter}를 통해 동적 라우팅을 설정한다.</p>
 *
 * <p>공통 스키마는 모든 테넌트 connection에서 접근 가능하므로 별도 DataSource를 구성하지 않는다.</p>
 *
 * <p>application.yml 설정 예시:</p>
 * <pre>
 * multitenant:
 *   datasource:
 *     meta:
 *       url: jdbc:oracle:thin:@host:1521/meta
 *       username: meta_user
 *       password: meta_pass
 * </pre>
 */
@Configuration
public class MultiTenantDataSourceConfig {

    /**
     * 메타 스키마 DataSource 프로퍼티.
     *
     * @return 메타 스키마 DataSourceProperties
     */
    @Bean
    @ConfigurationProperties("multitenant.datasource.meta")
    public DataSourceProperties metaDataSourceProperties() {
        return new DataSourceProperties();
    }

    /**
     * 메타 스키마용 DataSource.
     * 복제 설정(REPL_CONFIG), SAGA 트랜잭션 이력 등 메타 정보 관리에 사용한다.
     *
     * @return 메타 스키마 DataSource
     */
    @Bean(name = "metaSchemaDataSource")
    public DataSource metaSchemaDataSource() {
        return metaDataSourceProperties()
                .initializeDataSourceBuilder()
                .build();
    }

    /**
     * 테넌트별 DataSource 관리 매니저.
     *
     * @param metaSchemaDataSource   메타 스키마 DataSource
     * @return TenantDataSourceManager 인스턴스
     */
    @Bean
    public TenantDataSourceManager tenantDataSourceManager(
            @Qualifier("metaSchemaDataSource") DataSource metaSchemaDataSource) {
        return new TenantDataSourceManager(metaSchemaDataSource);
    }

    /**
     * 테넌트 ID 기반 동적 DataSource 라우터.
     * {@link TenantContext}에 설정된 테넌트 ID에 따라 적절한 DataSource를 선택한다.
     *
     * @param tenantDataSourceManager 테넌트 DataSource 매니저
     * @return Primary DataSource로 등록되는 TenantDataSourceRouter
     */
    @Bean
    @Primary
    public DataSource tenantDataSourceRouter(TenantDataSourceManager tenantDataSourceManager) {
        TenantDataSourceRouter router = new TenantDataSourceRouter();

        Map<Object, Object> targetDataSources = new HashMap<>(
                tenantDataSourceManager.getTenantDataSources());
        router.setTargetDataSources(targetDataSources);

        router.afterPropertiesSet();
        return router;
    }
}
