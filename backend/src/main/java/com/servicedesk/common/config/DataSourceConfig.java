package com.servicedesk.common.config;

import java.util.Objects;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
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
 * 双数据源装配：MySQL 承载 13 张业务表，PostgreSQL 承载向量表 {@code kb_chunk}。
 *
 * <p>
 * 属于公共配置层，只负责「把两个库接进来」，不含任何业务语义。三条装配约束：
 * </p>
 *
 * <ul>
 * <li><b>MySQL 必须手写</b>：{@code DataSourceAutoConfiguration} 的生效条件是
 * {@code @ConditionalOnMissingBean(DataSource.class)}，只要声明了 {@link #pgDataSource}，
 * 自动配置整体退出，MySQL 数据源不会再被创建；</li>
 * <li><b>MySQL 必须 {@code @Primary}</b>：MyBatis-Plus 自动配置的
 * {@code @ConditionalOnSingleCandidate(DataSource.class)} 靠它把 MySQL 选成唯一候选，
 * 否则 12 个既有 Mapper 会全部绑到 PG 上；</li>
 * <li><b>MySQL 的 SqlSessionFactory 也必须手写</b>：见 {@link #mysqlSqlSessionFactory}，
 * 原因是 MyBatis-Plus 自动配置的工厂带 {@code @ConditionalOnMissingBean(SqlSessionFactory.class)}，
 * 只要出现任何一个 {@code SqlSessionFactory}（包括 PG 的），它就会整体跳过；</li>
 * <li><b>PG 用独立 {@code SqlSessionFactory}</b>：见 {@link #pgSqlSessionFactory}，
 * 并由类上的 {@code @MapperScan} 只绑定 {@code com.servicedesk.pg.mapper} 包。</li>
 * </ul>
 *
 * <p>
 * 为什么 PG 的 Mapper 单独一个包：{@code @MapperScan} 是递归扫描且没有排除过滤器，
 * 把 PG Mapper 放进 {@code com.servicedesk.mapper} 会被启动类的扫描抢走、绑到 MySQL 会话，
 * 运行时才炸出 {@code relation "kb_chunk" does not exist}。用包隔离是 MyBatis 多数据源的主流做法。
 * </p>
 */
@Configuration
@MapperScan(basePackages = "com.servicedesk.pg.mapper", sqlSessionFactoryRef = "pgSqlSessionFactory")
public class DataSourceConfig {

    /**
     * MySQL 主数据源属性，绑定原有 {@code spring.datasource} 配置，字段口径不变。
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
     * <p>
     * {@code @Primary} 保证 MyBatis-Plus 自动配置以它为唯一候选；
     * 方法上的 {@code @ConfigurationProperties("spring.datasource.hikari")} 不能省：
     * 手写数据源后，Boot 对 {@code spring.datasource.hikari.*} 的自动绑定已随自动配置一起退出，
     * 没有它连接池参数会静默失效。
     * </p>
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
     * PG 向量库属性，独立前缀 {@code pg.datasource}，与 MySQL 完全隔离。
     *
     * @return 绑定后的数据源属性
     */
    @Bean
    @ConfigurationProperties("pg.datasource")
    public DataSourceProperties pgDataSourceProperties() {
        return new DataSourceProperties();
    }

    /**
     * PG 数据源，只给索引任务与后续检索使用。
     *
     * <p>
     * 连接池刻意小于 MySQL：PG 侧只有知识库索引线程池（最多 4 线程）与检索在用，
     * 池子开大只会白占连接数。{@code stringtype=unspecified} 在配置的 URL 里，
     * 否则写入 {@code vector} 列时驱动会把 String 当 varchar 发送而报类型不匹配。
     * </p>
     *
     * @param properties PG 数据源属性
     * @return Hikari 数据源
     */
    @Bean
    @ConfigurationProperties("pg.datasource.hikari")
    public HikariDataSource pgDataSource(
            @Qualifier("pgDataSourceProperties") DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    /**
     * MySQL 主库的 SqlSessionFactory，保留 MyBatis-Plus 的全部能力。
     *
     * <p>
     * 为什么不能交给自动配置：{@code MybatisPlusAutoConfiguration#sqlSessionFactory} 带
     * {@code @ConditionalOnMissingBean(SqlSessionFactory.class)}，只要容器里出现任意一个
     * {@code SqlSessionFactory}（哪怕是 PG 的），它就会整体跳过。跳过之后启动类的
     * {@code @MapperScan} 会把 12 个 MySQL Mapper 绑到 PG 会话上，运行时报
     * {@code Invalid bound statement (not found): ...delete}——BaseMapper 的方法一个都不认识。
     * </p>
     *
     * <p>
     * 三段配置一个都不能省：{@link MybatisPlusProperties} 提供 yml 里的驼峰映射与
     * {@code id-type: auto}；{@link MybatisPlusInterceptor} 是分页与乐观锁插件，
     * 漏挂会让 {@code selectPage} 静默退化成全表查询；{@code mapperLocations} 供后续 XML 使用。
     * </p>
     *
     * @param mysqlDataSource        MySQL 数据源
     * @param properties             MyBatis-Plus 配置（由自动配置注册，本方法只消费）
     * @param mybatisPlusInterceptor 分页与乐观锁插件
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

    /**
     * PG 专用 SqlSessionFactory，只服务 {@code com.servicedesk.pg.mapper}。
     *
     * <p>
     * 用原生 {@code Configuration} 而不是 MyBatis-Plus 的实现：PG 侧只有手写 SQL，
     * 不需要 BaseMapper 的方法注入（继承了反而运行时报 Invalid bound statement）。
     * 也刻意不挂 {@code MybatisPlusInterceptor}：其中的分页组件按 {@code DbType.MYSQL} 生成
     * {@code LIMIT ?,?}，挂到 PG 上会直接语法错。
     * </p>
     *
     * @param pgDataSource PG 数据源
     * @return 只服务 PG Mapper 的会话工厂
     * @throws Exception 构建失败时抛出；启动即失败好过运行期才发现 Mapper 没绑上
     */
    @Bean
    public SqlSessionFactory pgSqlSessionFactory(
            @Qualifier("pgDataSource") DataSource pgDataSource) throws Exception {
        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(pgDataSource);
        org.apache.ibatis.session.Configuration configuration =
                new org.apache.ibatis.session.Configuration();
        // kb_chunk 全为下划线列名，不开驼峰回填会得到 heading/tokenCount 全 null 的"半空"对象
        configuration.setMapUnderscoreToCamelCase(true);
        factoryBean.setConfiguration(configuration);
        return Objects.requireNonNull(factoryBean.getObject(), "pgSqlSessionFactory 构建失败");
    }
}
