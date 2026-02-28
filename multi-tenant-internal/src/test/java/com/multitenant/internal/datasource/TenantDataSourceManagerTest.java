package com.multitenant.internal.datasource;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TenantDataSourceManagerTest {

    private TenantDataSourceManager manager;
    private DataSource metaDs;

    @BeforeEach
    void setUp() {
        metaDs = createH2DataSource("meta");
        manager = new TenantDataSourceManager(metaDs);
    }

    @Test
    void shouldReturnMetaSchemaDataSource() {
        assertThat(manager.getMetaSchemaDataSource()).isSameAs(metaDs);
    }

    @Test
    void shouldRegisterAndRetrieveTenantDataSource() {
        DataSource tenantADs = createH2DataSource("tenantA");
        manager.registerTenant("tenantA", tenantADs);

        assertThat(manager.getDataSource("tenantA")).isSameAs(tenantADs);
    }

    @Test
    void shouldCreateSqlSessionFactoryOnRegistration() {
        manager.registerTenant("tenantA", createH2DataSource("tenantA"));

        assertThat(manager.getSqlSessionFactory("tenantA")).isNotNull();
    }

    @Test
    void shouldThrowForUnregisteredTenantDataSource() {
        assertThatThrownBy(() -> manager.getDataSource("unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("등록되지 않은 테넌트");
    }

    @Test
    void shouldThrowForUnregisteredTenantSqlSessionFactory() {
        assertThatThrownBy(() -> manager.getSqlSessionFactory("unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("등록되지 않은 테넌트");
    }

    @Test
    void shouldReportHasTenantCorrectly() {
        assertThat(manager.hasTenant("tenantA")).isFalse();

        manager.registerTenant("tenantA", createH2DataSource("tenantA"));

        assertThat(manager.hasTenant("tenantA")).isTrue();
    }

    @Test
    void shouldReturnImmutableTenantDataSourcesMap() {
        manager.registerTenant("tenantA", createH2DataSource("tenantA"));

        var map = manager.getTenantDataSources();
        assertThat(map).hasSize(1);
        assertThatThrownBy(() -> map.put("tenantB", createH2DataSource("tenantB")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private DataSource createH2DataSource(String name) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
}
