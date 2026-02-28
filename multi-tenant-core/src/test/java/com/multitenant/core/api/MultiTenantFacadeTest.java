package com.multitenant.core.api;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.multitenant.api.model.CommonSchemaRequest;
import com.multitenant.api.model.CommonSchemaResult;
import com.multitenant.api.model.CommonSchemaSagaRequest;
import com.multitenant.api.model.CrossTenantQueryRequest;
import com.multitenant.api.model.CrossTenantQueryResult;
import com.multitenant.api.model.CrossTenantTransactionRequest;
import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.model.SagaResult;
import com.multitenant.api.model.TransactionHistory;
import com.multitenant.api.model.TransactionHistoryQuery;
import com.multitenant.api.model.TransactionStatus;
import com.multitenant.api.model.enums.SagaStatus;
import com.multitenant.api.service.CommonSchemaService;
import com.multitenant.api.service.CrossTenantService;
import com.multitenant.api.service.ReplicationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MultiTenantFacadeTest {

    @Mock
    private ReplicationService replicationService;
    @Mock
    private CrossTenantService crossTenantService;
    @Mock
    private CommonSchemaService commonSchemaService;

    private MultiTenantFacade facade;

    @BeforeEach
    void setUp() {
        facade = new MultiTenantFacade(replicationService, crossTenantService, commonSchemaService);
    }

    @Test
    @DisplayName("replicate는 ReplicationService에 위임한다")
    void replicateDelegatesToReplicationService() {
        ReplicationRequest request = ReplicationRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();
        ReplicationResult expected = ReplicationResult.builder().success(true).build();
        when(replicationService.replicate(request)).thenReturn(expected);

        ReplicationResult result = facade.replicate(request);

        assertThat(result).isSameAs(expected);
        verify(replicationService).replicate(request);
    }

    @Test
    @DisplayName("deleteReplicated는 ReplicationService에 위임한다")
    void deleteReplicatedDelegatesToReplicationService() {
        ReplicationDeleteRequest request = ReplicationDeleteRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").contractId("C001").build();
        ReplicationResult expected = ReplicationResult.builder().success(true).build();
        when(replicationService.deleteReplicated(request)).thenReturn(expected);

        ReplicationResult result = facade.deleteReplicated(request);

        assertThat(result).isSameAs(expected);
        verify(replicationService).deleteReplicated(request);
    }

    @Test
    @DisplayName("executeTransaction은 CrossTenantService에 위임한다")
    void executeTransactionDelegatesToCrossTenantService() {
        CrossTenantTransactionRequest request = CrossTenantTransactionRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB").build();
        SagaResult expected = SagaResult.builder().status(SagaStatus.SUCCESS).build();
        when(crossTenantService.executeTransaction(request)).thenReturn(expected);

        SagaResult result = facade.executeTransaction(request);

        assertThat(result).isSameAs(expected);
        verify(crossTenantService).executeTransaction(request);
    }

    @Test
    @DisplayName("processSingleTransaction은 CommonSchemaService에 위임한다")
    void processSingleTransactionDelegatesToCommonSchemaService() {
        CommonSchemaRequest request = CommonSchemaRequest.builder()
                .sourceTenant("tenantA").targetTenant("tenantB")
                .operationType("PAYMENT").build();
        CommonSchemaResult expected = CommonSchemaResult.builder().success(true).build();
        when(commonSchemaService.processSingleTransaction(request)).thenReturn(expected);

        CommonSchemaResult result = facade.processSingleTransaction(request);

        assertThat(result).isSameAs(expected);
        verify(commonSchemaService).processSingleTransaction(request);
    }
}
