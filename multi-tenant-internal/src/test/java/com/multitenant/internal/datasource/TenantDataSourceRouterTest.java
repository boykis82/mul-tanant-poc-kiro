package com.multitenant.internal.datasource;

import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

class TenantDataSourceRouterTest {

    private TenantDataSourceRouter router;

    @BeforeEach
    void setUp() {
        router = new TenantDataSourceRouter();

        Map<Object, Object> targetDataSources = new HashMap<>();
        targetDataSources.put("tenantA", createDataSource("tenantA"));
        targetDataSources.put("tenantB", createDataSource("tenantB"));
        router.setTargetDataSources(targetDataSources);
        router.afterPropertiesSet();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void shouldReturnTenantIdAsLookupKey() {
        TenantContext.setCurrentTenant("tenantA");

        assertThat(router.determineCurrentLookupKey()).isEqualTo("tenantA");
    }

    @Test
    void shouldReturnNullWhenNoTenantSet() {
        assertThat(router.determineCurrentLookupKey()).isNull();
    }

    @Test
    void shouldSwitchLookupKeyWhenTenantChanges() {
        TenantContext.setCurrentTenant("tenantA");
        assertThat(router.determineCurrentLookupKey()).isEqualTo("tenantA");

        TenantContext.setCurrentTenant("tenantB");
        assertThat(router.determineCurrentLookupKey()).isEqualTo("tenantB");
    }

    private DataSource createDataSource(String name) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
}
