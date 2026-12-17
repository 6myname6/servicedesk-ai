package com.servicedesk.common.config;

import java.util.Objects;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.Resource;
import org.springframework.util.StringUtils;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusProperties;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 数据源装配：MySQL 承载全部业务表，向量存储已迁至 Qdrant（不经过数据源）。
 *
 * <p>
 * 属于公共配置层，只负责「把 MySQL 接进来」，不含任何业务语义。两条装配约束：
 * </p>
 *
 * <ul>
 * <li>MySQL 数据源显式声明并标 {@code @Primary}，同时绑定 {@code spring.datasource.hikari.*}，
 * 手写数据源后 Boot 对连接池参数的自动绑定会退出，漏绑会让连接池配置静默失效；</li>
 * <li>MySQL 的 {@code SqlSessionFactory} 显式声明并标 {@code @Primary}，供启动类
 * {@code @MapperScan(basePackages = "com.servicedesk.mapper", sqlSessionFactoryRef = "mysqlSqlSessionFactory")}
 * 绑定；{@link MybatisPlusProperties} 提供 yml 里的驼峰映射与 id 策略，
 * {@link MybatisPlusInterceptor} 挂分页与租户插件，漏挂会让分页或租户过滤静默失效。</li>
 * </ul>
 */
@Configuration
public class DataSourceConfig {

    /**
     * MySQL 主数据源属性，绑定 {@code spring.datasource} 配置。
     *
     * @return 绑定后的数据源属性
     */
    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    public DataSourceProperties mysqlDataSourceProperties() {
        return new DataSourceProperties();
    }

    /**
     * MySQL 主数据源。
     *
     * @param properties MySQL 数据源属性
     * @return Hikari 数据源
     */
    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource mysqlDataSource(
            @Qualifier("mysqlDataSourceProperties") DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    /**
     * MySQL 主库的 SqlSessionFactory，保留 MyBatis-Plus 的全部能力。
     *
     * <p>
     * 三段配置一个都不能省：{@link MybatisPlusProperties} 提供 yml 里的驼峰映射与
     * {@code id-type: auto}；{@link MybatisPlusInterceptor} 是分页、乐观锁与租户插件，
     * 漏挂会让 {@code selectPage} 或租户过滤静默失效；{@code mapperLocations} 供后续 XML 使用。
     * </p>
     *
     * @param mysqlDataSource        MySQL 数据源
     * @param properties             MyBatis-Plus 配置（由自动配置注册，本方法只消费）
     * @param mybatisPlusInterceptor 分页、乐观锁与租户插件
     * @return MySQL 会话工厂
     * @throws Exception 构建失败时抛出，启动即失败好过运行期才发现
     */
    @Bean
    @Primary
    public SqlSessionFactory mysqlSqlSessionFactory(
            @Qualifier("mysqlDataSource") DataSource mysqlDataSource,
            MybatisPlusProperties properties,
            MybatisPlusInterceptor mybatisPlusInterceptor) throws Exception {
        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(mysqlDataSource);
        // yml 的 mybatis-plus.configuration.* 只描述差异项，先应用到一个全新的 MyBatis 配置上再交给工厂
        MybatisConfiguration configuration = new MybatisConfiguration();
        MybatisPlusProperties.CoreConfiguration coreConfiguration = properties.getConfiguration();
        if (coreConfiguration != null) {
            coreConfiguration.applyTo(configuration);
        }
        factoryBean.setConfiguration(configuration);
        if (properties.getGlobalConfig() != null) {
            factoryBean.setGlobalConfig(properties.getGlobalConfig());
        }
        Resource[] mapperLocations = properties.resolveMapperLocations();
        if (mapperLocations.length > 0) {
            factoryBean.setMapperLocations(mapperLocations);
        }
        if (StringUtils.hasText(properties.getTypeAliasesPackage())) {
            factoryBean.setTypeAliasesPackage(properties.getTypeAliasesPackage());
        }
        factoryBean.setPlugins(mybatisPlusInterceptor);
        return Objects.requireNonNull(factoryBean.getObject(), "mysqlSqlSessionFactory 构建失败");
    }
}
