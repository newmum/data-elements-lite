package com.linewell.dataelement.config;

import lombok.Data;
import java.util.List;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.metadata.query.JdbcDataQueryExecutor;
import com.linewell.dataelement.integration.metadata.query.JdbcDataQueryExecutor.PaginationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 元数据探查配置类
 * 
 * @author MetaUtil
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "metadata.explorer")
public class MetadataExplorerConfig {

    /**
     * 默认抽样数量
     */
    private int defaultSampleSize = 100;

    /**
     * 最大抽样数量
     */
    private int maxSampleSize = 10000;

    /**
     * 连接超时时间(秒)
     */
    private int connectionTimeout = 30;

    /**
     * 查询超时时间(秒)
     */
    private int queryTimeout = 60;

    // 方言差异只由参数表达；分页、授权字段和 JDBC 执行仍由同一技术实现维护。
    @Bean(name = "damengDataQueryExecutor")
    public JdbcDataQueryExecutor damengDataQueryExecutor() {
        return new JdbcDataQueryExecutor(List.of(DatabaseType.DAMENG), '"', PaginationStyle.OFFSET_FETCH);
    }

    @Bean(name = "GBase8aDataQueryExecutor")
    public JdbcDataQueryExecutor GBase8aDataQueryExecutor() {
        return new JdbcDataQueryExecutor(List.of(DatabaseType.GBASE8A), '`', PaginationStyle.LIMIT_OFFSET);
    }

    

    @Bean(name = "mySqlLikeDataQueryExecutor")
    public JdbcDataQueryExecutor mySqlLikeDataQueryExecutor() {
        return new JdbcDataQueryExecutor(List.of(DatabaseType.MYSQL), '`', PaginationStyle.LIMIT_OFFSET);
    }

    @Bean(name = "oracleLikeDataQueryExecutor")
    public JdbcDataQueryExecutor oracleLikeDataQueryExecutor() {
        return new JdbcDataQueryExecutor(List.of(DatabaseType.ORACLE), '"', PaginationStyle.ROWNUM);
    }

    

    

    @Bean(name="GBase8sDataQueryExecutor")
    public JdbcDataQueryExecutor GBase8sDataQueryExecutor() {
        return new JdbcDataQueryExecutor(List.of(DatabaseType.GBASE8S),'"',PaginationStyle.FIRST_SKIP);
    }
}
