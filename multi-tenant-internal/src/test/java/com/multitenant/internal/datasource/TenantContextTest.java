package com.multitenant.internal.datasource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TenantContextTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void shouldSetAndGetCurrentTenant() {
        TenantContext.setCurrentTenant("tenantA");

        assertThat(TenantContext.getCurrentTenant()).isEqualTo("tenantA");
    }

    @Test
    void shouldReturnNullWhenNoTenantSet() {
        assertThat(TenantContext.getCurrentTenant()).isNull();
    }

    @Test
    void shouldClearCurrentTenant() {
        TenantContext.setCurrentTenant("tenantA");
        TenantContext.clear();

        assertThat(TenantContext.getCurrentTenant()).isNull();
    }

    @Test
    void shouldOverwritePreviousTenant() {
        TenantContext.setCurrentTenant("tenantA");
        TenantContext.setCurrentTenant("tenantB");

        assertThat(TenantContext.getCurrentTenant()).isEqualTo("tenantB");
    }

    @Test
    void shouldIsolateTenantsAcrossThreads() throws InterruptedException {
        TenantContext.setCurrentTenant("tenantA");

        String[] otherThreadTenant = new String[1];
        Thread thread = new Thread(() -> {
            otherThreadTenant[0] = TenantContext.getCurrentTenant();
        });
        thread.start();
        thread.join();

        assertThat(TenantContext.getCurrentTenant()).isEqualTo("tenantA");
        assertThat(otherThreadTenant[0]).isNull();
    }
}
