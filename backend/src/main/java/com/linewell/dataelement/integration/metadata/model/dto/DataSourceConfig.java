package com.linewell.dataelement.integration.metadata.model.dto;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import lombok.Data;
import java.util.Map;
import java.util.LinkedHashMap;
@Data
public class DataSourceConfig {
    private DatabaseType databaseType;
    private String host, database, schema, resolvedSchema, charset, nationalCharset, username, password, extraParams, jdbcUrl;
    private Integer port, connectionTimeout;
    private Map<String,String> jdbcProperties = new LinkedHashMap<>();
    private Map<String,Object> connectorProperties = new LinkedHashMap<>();
    public DatabaseType getEffectiveDatabaseType() { return databaseType; }
    public String getJdbcDriverClass() { return databaseType.getDriverClass(); }
    public int getPortOrDefault() { return port != null ? port : databaseType.getDefaultPort(); }
    public String buildJdbcUrl() {
        if (jdbcUrl != null && !jdbcUrl.trim().isEmpty()) return jdbcUrl.trim();
        StringBuilder url = new StringBuilder();
        switch (databaseType) {
            case MYSQL:
                url.append("jdbc:mysql://").append(host).append(":").append(getPortOrDefault());
                if (database != null && !database.isEmpty()) {
                    url.append("/").append(database);
                }
                if (extraParams != null && !extraParams.isEmpty()) {
                    url.append("?").append(extraParams);
                } else {
                    url.append("?useSSL=false&serverTimezone=GMT%2B8&allowPublicKeyRetrieval=true");
                }
                break;

            case ORACLE:
                url.append("jdbc:oracle:thin:@").append(host).append(":").append(getPortOrDefault());
                if (database != null && !database.isEmpty()) {
                    url.append(":").append(database);
                }
                break;
                
            case GBASE8A:
                url.append("jdbc:gbase://").append(host).append(":").append(getPortOrDefault());
                if (database != null && !database.isEmpty()) {
                    url.append("/").append(database);
                }
                if (extraParams != null && !extraParams.isEmpty()) {
                    url.append("?").append(extraParams);
                } else {
                    url.append("?characterEncoding=utf8");
                }
                break;

            case GBASE8S:
                url.append("jdbc:gbasedbt-sqli://").append(host).append(":").append(getPortOrDefault());
                if (database != null && !database.isEmpty()) {
                    url.append("/").append(database);
                }
                if (extraParams != null && !extraParams.isEmpty()) {
                    url.append(":").append(extraParams);
                }
                break;

            case DAMENG:
                // 达梦 DM8 JDBC URL: jdbc:dm://host:port/database?param=value&...
                url.append("jdbc:dm://").append(host).append(":").append(getPortOrDefault());
                if (database != null && !database.isEmpty()) {
                    url.append("/").append(database);
                }
                String dmParams = extraParams;
                if (schema != null && !schema.isEmpty()) {
                    // 若未显式指定 schema，则自动补上（达梦连接串参数通常为 schema=xxx）
                    if (dmParams == null || dmParams.isEmpty()) {
                        dmParams = "schema=" + schema;
                    } else if (!dmParams.toUpperCase().contains("SCHEMA=")) {
                        dmParams = dmParams + "&schema=" + schema;
                    }
                }
                if (dmParams != null && !dmParams.isEmpty()) {
                    url.append("?").append(dmParams);
                }
                break;
                
            default: throw new IllegalArgumentException("不支持的数据源类型");
        }
        return url.toString();
    }
}
