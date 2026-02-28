package com.multitenant.core.config;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.mapper.MapperScannerConfigurer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * 멀티테넌트 컴포넌트 Spring 설정.
 * <p>
 * 메타 스키마에 대한 SqlSessionFactory를 구성하고,
 * 메타 스키마 매퍼 인터페이스를 스캔하여 등록한다.
 * </p>
 * <p>
 * 공통 스키마는 모든 테넌트 connection에서 접근 가능하므로 별도 SqlSessionFactory를 구성하지 않는다.
 * 컴포넌트 Bean(ReplicationEngine, CrossTenantCoordinator, CommonSchemaProcessor,
 * SagaManagerImpl)은 각각 @Service/@Component 어노테이션으로 자동 스캔된다.
 * </p>
 */
@Configuration
public class MultiTenantComponentConfig {

    /**
     * 메타 스키마용 SqlSessionFactory.
     * <p>
     * REPL_CONFIG, SAGA_TRANSACTION, SAGA_STEP_LOG, REPL_EXECUTION_LOG 등
     * 메타 정보 테이블에 대한 매퍼가 이 SqlSessionFactory를 사용한다.
     * </p>
     *
     * @param metaSchemaDataSource 메타 스키마 DataSource
     * @return 메타 스키마 SqlSessionFactory
     */
    @Bean(name = "metaSchemaSqlSessionFactory")
    public SqlSessionFactory metaSchemaSqlSessionFactory(
            @Qualifier("metaSchemaDataSource") DataSource metaSchemaDataSource) throws Exception {
        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(metaSchemaDataSource);
        factoryBean.setMapperLocations(
                new PathMatchingResourcePatternResolver()
                        .getResources("classpath:mapper/*.xml"));
        return factoryBean.getObject();
    }

    /**
     * 메타 스키마 매퍼 스캐너.
     * <p>
     * com.multitenant.internal.mapper 패키지의 매퍼 인터페이스를
     * metaSchemaSqlSessionFactory에 바인딩한다.
     * </p>
     */
    @Bean
    public MapperScannerConfigurer metaSchemaMapperScannerConfigurer() {
        MapperScannerConfigurer configurer = new MapperScannerConfigurer();
        configurer.setBasePackage("com.multitenant.internal.mapper");
        configurer.setSqlSessionFactoryBeanName("metaSchemaSqlSessionFactory");
        return configurer;
    }
}
