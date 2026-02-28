package com.multitenant.core.replication;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import net.jqwik.api.*;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

import com.multitenant.api.model.ReplicationDeleteRequest;
import com.multitenant.api.model.ReplicationResult;
import com.multitenant.api.service.ReplicationConfigService;
import com.multitenant.internal.datasource.TenantDataSourceManager;
import com.multitenant.internal.mapper.ReplicationExecutionLogMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Property 5: 활성 업무 참조 시 삭제 거부
 * <p>
 * 임의의 복제 데이터에 대해, 해당 데이터를 참조하는 활성 업무가 존재하면
 * 삭제 요청은 거부되어야 하고, 참조 중인 업무 목록이 반환되어야 한다.
 * </p>
 * <b>Validates: Requirements 2.5, 2.6</b>
 */
@Tag("Feature: multi-tenant-poc, Property 5: 활성 업무 참조 시 삭제 거부")
class ReplicationEngineActiveRefRejectionPBTTest {

    // ── Arbitrary Providers ──

    @Provide
    Arbitrary<String> tenantIds() {
        return Arbitraries.of("tenantA", "tenantB", "tenantC", "tenantD", "tenantE");
    }

    @Provide
    Arbitrary<String> contractIds() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(10)
                .map(s -> "C" + s.toUpperCase());
    }

    /**
     * Generates a non-empty list of unique business IDs representing active references.
     */
    @Provide
    Arbitrary<List<String>> activeBusinessIds() {
        return Arbitraries.strings()
                .alpha()
                .ofMinLength(3)
                .ofMaxLength(8)
                .map(s -> "BIZ" + s.toUpperCase())
                .list().ofMinSize(1).ofMaxSize(10)
                .map(ids -> {
                    // Ensure uniqueness
                    var seen = new HashSet<String>();
                    var unique = new ArrayList<String>();
                    for (String id : ids) {
                        if (seen.add(id)) {
                            unique.add(id);
                        }
                    }
                    return unique.isEmpty() ? List.of("BIZ_DEFAULT") : unique;
                });
    }

    /**
     * Generates a complete scenario for active-reference rejection testing.
     */
    @Provide
    Arbitrary<ActiveRefScenario> activeRefScenarios() {
        return Combinators.combine(
                tenantIds(),
                tenantIds(),
                contractIds(),
                activeBusinessIds()
        ).as((source, target, contractId, bizIds) -> {
            if (source.equals(target)) {
                target = source.equals("tenantA") ? "tenantB" : "tenantA";
            }
            return new ActiveRefScenario(source, target, contractId, bizIds);
        });
    }

    record ActiveRefScenario(
            String sourceTenant,
            String targetTenant,
            String contractId,
            List<String> activeBusinessIds
    ) {}

    // ── Property Test ──

    /**
     * Property 5: 활성 업무 참조 시 삭제 거부
     * <p>
     * 임의의 복제 데이터에 대해 활성 업무 참조 존재 시 삭제 거부 및 참조 업무 목록 반환 검증.
     * deleteReplicated() 호출 시 활성 업무 참조가 존재하면:
     * 1) 결과의 success가 false여야 한다
     * 2) referencingBusinesses에 정확한 참조 업무 목록이 반환되어야 한다
     * 3) 실제 삭제 작업이 수행되지 않아야 한다 (getReplicationRules 호출 없음)
     * 4) totalRecordCount가 0이어야 한다
     * </p>
     * <b>Validates: Requirements 2.5, 2.6</b>
     */
    @Property(tries = 100)
    void deleteWithActiveReferencesShouldBeRejectedAndReturnReferenceList(
            @ForAll("activeRefScenarios") ActiveRefScenario scenario
    ) {
        // ── Setup mocks ──
        ReplicationConfigService configService = mock(ReplicationConfigService.class);
        TenantDataSourceManager dataSourceManager = mock(TenantDataSourceManager.class);
        ReplicationExecutionLogMapper logMapper = mock(ReplicationExecutionLogMapper.class);
        ReplicationEngine engine = new ReplicationEngine(configService, dataSourceManager, logMapper);

        SqlSessionFactory targetFactory = mock(SqlSessionFactory.class);
        when(dataSourceManager.getSqlSessionFactory(scenario.targetTenant())).thenReturn(targetFactory);

        // Simulate active business references returned from DB
        SqlSession refCheckSession = mock(SqlSession.class);
        when(targetFactory.openSession()).thenReturn(refCheckSession);

        List<Map<String, Object>> referenceRows = scenario.activeBusinessIds().stream()
                .map(bizId -> {
                    Map<String, Object> row = new HashMap<>();
                    row.put("BUSINESS_ID", bizId);
                    return row;
                })
                .toList();
        doReturn(referenceRows).when(refCheckSession)
                .selectList(eq("checkActiveBusinessReferences"), any());

        // ── Execute delete ──
        ReplicationDeleteRequest deleteRequest = ReplicationDeleteRequest.builder()
                .sourceTenant(scenario.sourceTenant())
                .targetTenant(scenario.targetTenant())
                .contractId(scenario.contractId())
                .build();

        ReplicationResult result = engine.deleteReplicated(deleteRequest);

        // ── Verify: deletion is rejected ──
        assertThat(result.isSuccess())
                .as("Deletion should be rejected when active business references exist")
                .isFalse();

        // ── Verify: referencing businesses list matches exactly ──
        assertThat(result.getReferencingBusinesses())
                .as("Referencing businesses should contain all active business IDs")
                .isNotNull()
                .containsExactlyElementsOf(scenario.activeBusinessIds());

        // ── Verify: no records were deleted ──
        assertThat(result.getTotalRecordCount())
                .as("No records should be deleted when references exist")
                .isZero();

        // ── Verify: table details are empty (no deletion attempted) ──
        assertThat(result.getTableDetails())
                .as("No table details should be present since deletion was not attempted")
                .isEmpty();

        // ── Verify: replication rules were never queried (deletion short-circuited) ──
        verify(configService, never()).getReplicationRules(anyString());

        // ── Verify: no execution log was written ──
        verify(logMapper, never()).insert(any());
    }
}
