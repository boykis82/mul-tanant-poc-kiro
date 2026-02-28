package com.multitenant.internal.datasource;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * 테넌트별 DataSource 및 SqlSessionFactory를 관리하는 매니저.
 *
 * <p>크로스테넌트 작업 시 복수의 DataSource를 동시에 사용해야 하므로,
 * {@link TenantDataSourceRouter}를 통한 라우팅 외에 특정 테넌트의 DataSource를
 * 직접 획득할 수 있는 기능을 제공한다.</p>
 *
 * <p>각 테넌트 DataSource에 대해 독립적인 {@link SqlSessionFactory}를 구성하여
 * MyBatis 매퍼를 테넌트별로 실행할 수 있도록 지원한다.</p>
 *
 * <p>공통 스키마는 모든 테넌트 connection에서 접근 가능하므로 별도 DataSource를 관리하지 않는다.</p>
 */
@Slf4j
@Component
public class TenantDataSourceManager {

    private final Map<String, DataSource> tenantDataSources = new ConcurrentHashMap<>();
    private final Map<String, SqlSessionFactory> tenantSqlSessionFactories = new ConcurrentHashMap<>();
    private final DataSource metaSchemaDataSource;

    /**
     * TenantDataSourceManager를 생성한다.
     *
     * @param metaSchemaDataSource   메타 스키마용 DataSource
     */
    public TenantDataSourceManager(DataSource metaSchemaDataSource) {
        this.metaSchemaDataSource = metaSchemaDataSource;
    }

    /**
     * 특정 테넌트의 DataSource를 직접 획득한다.
     * 크로스테넌트 작업 시 복수의 DataSource를 동시에 사용할 때 활용한다.
     *
     * @param tenantId 테넌트 식별자
     * @return 해당 테넌트의 DataSource
     * @throws IllegalArgumentException 등록되지 않은 테넌트 ID인 경우
     */
    public DataSource getDataSource(String tenantId) {
        DataSource dataSource = tenantDataSources.get(tenantId);
        if (dataSource == null) {
            throw new IllegalArgumentException("등록되지 않은 테넌트입니다: " + tenantId);
        }
        return dataSource;
    }

    /**
     * 메타 스키마용 DataSource를 반환한다.
     * 복제 설정, SAGA 트랜잭션 이력 등 메타 정보 관리에 사용한다.
     *
     * @return 메타 스키마 DataSource
     */
    public DataSource getMetaSchemaDataSource() {
        return metaSchemaDataSource;
    }

    /**
     * 특정 테넌트의 SqlSessionFactory를 획득한다.
     * 테넌트별 독립적인 MyBatis 세션을 생성할 때 사용한다.
     *
     * @param tenantId 테넌트 식별자
     * @return 해당 테넌트의 SqlSessionFactory
     * @throws IllegalArgumentException 등록되지 않은 테넌트 ID인 경우
     */
    public SqlSessionFactory getSqlSessionFactory(String tenantId) {
        SqlSessionFactory factory = tenantSqlSessionFactories.get(tenantId);
        if (factory == null) {
            throw new IllegalArgumentException("등록되지 않은 테넌트입니다: " + tenantId);
        }
        return factory;
    }

    /**
     * 새로운 테넌트를 등록한다.
     * DataSource 등록과 함께 해당 테넌트용 SqlSessionFactory를 자동 생성한다.
     *
     * @param tenantId   테넌트 식별자
     * @param dataSource 해당 테넌트의 DataSource
     */
    public void registerTenant(String tenantId, DataSource dataSource) {
        tenantDataSources.put(tenantId, dataSource);
        try {
            SqlSessionFactory sqlSessionFactory = createSqlSessionFactory(dataSource);
            tenantSqlSessionFactories.put(tenantId, sqlSessionFactory);
            log.info("테넌트 등록 완료: {}", tenantId);
        } catch (Exception e) {
            tenantDataSources.remove(tenantId);
            throw new IllegalStateException(
                    "테넌트 SqlSessionFactory 생성 실패: " + tenantId, e);
        }
    }

    /**
     * 등록된 테넌트 DataSource 맵을 반환한다.
     * {@link TenantDataSourceRouter} 초기화 시 targetDataSources로 사용한다.
     *
     * @return 테넌트 ID를 키로 하는 DataSource 맵 (불변 뷰)
     */
    public Map<String, DataSource> getTenantDataSources() {
        return Map.copyOf(tenantDataSources);
    }

    /**
     * 특정 테넌트가 등록되어 있는지 확인한다.
     *
     * @param tenantId 테넌트 식별자
     * @return 등록 여부
     */
    public boolean hasTenant(String tenantId) {
        return tenantDataSources.containsKey(tenantId);
    }

    private SqlSessionFactory createSqlSessionFactory(DataSource dataSource) throws Exception {
        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        return factoryBean.getObject();
    }
}
