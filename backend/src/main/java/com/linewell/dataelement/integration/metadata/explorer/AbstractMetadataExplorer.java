package com.linewell.dataelement.integration.metadata.explorer;

import com.linewell.dataelement.integration.metadata.exception.DataSourceConnectionException;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.linewell.dataelement.integration.metadata.model.dto.ColumnInfo;
import com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig;
import com.linewell.dataelement.integration.metadata.model.dto.TableInfo;
import com.linewell.dataelement.integration.metadata.ddl.DdlDialect;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcDriverPropertyResolver;
import com.linewell.dataelement.integration.metadata.model.dto.SampleDataResult;
import com.linewell.dataelement.integration.metadata.model.dto.SampleRequest;
import com.linewell.dataelement.integration.metadata.model.dto.SqlValidationResult;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcPreviewValues;
import com.linewell.dataelement.platform.persistence.jdbc.JdbcValueNormalizer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Driver;
import java.sql.DriverManager;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 抽象元数据探查器基类
 * 提供通用的JDBC操作和工具方法；基于 HikariCP 连接池缓存，同一数据源复用连接池，避免连接耗尽。
 *
 * @author MetaUtil
 */
@Slf4j
public abstract class AbstractMetadataExplorer implements MetadataExplorer {

    /** One SELECT on the managed connection; no full count, metadata enumeration, sort or row-level enrichment. */
    @Override
    public SampleDataResult sampleBounded(SampleRequest request) {
        return readBounded(request, null, List.of(), List.of());
    }

    @Override
    public SampleDataResult lookupBounded(SampleRequest request, String keyColumn,
            List<Object> keys, List<Map<String,Object>> filters) {
        if (keyColumn == null || keyColumn.isBlank() || keys == null || keys.isEmpty()
                || keys.size() > 1000 || filters == null || filters.size() > 16) {
            throw new IllegalArgumentException("字典批量核对范围无效");
        }
        return readBounded(request, keyColumn, keys, filters);
    }

    private SampleDataResult readBounded(SampleRequest request, String keyColumn,
            List<Object> keys, List<Map<String,Object>> filters) {
        if (request == null || request.getDataSource() == null || request.getSampleSize() == null
                || request.getSampleSize() < 1 || request.getSampleSize() > (keyColumn == null ? 1000 : 1001)
                || request.getColumns() == null || request.getColumns().length < 1
                || request.getColumns().length > 128 || request.getTableName() == null
                || request.getTableName().isBlank()
                || request.getWhereClause() != null && !request.getWhereClause().isBlank()) {
            throw new IllegalArgumentException("有界采样参数无效");
        }
        DataSourceConfig config = request.getDataSource();
        if (!config.getEffectiveDatabaseType().isRelational()) {
            throw new UnsupportedOperationException("当前连接器暂不支持有界数据自检采样");
        }
        var result = new SampleDataResult();
        result.setTableName(request.getTableName());
        result.setSampleSize(request.getSampleSize());
        result.setSampleMethod("FIRST");
        var data = new ArrayList<Map<String,Object>>();
        long estimatedBytes = 0;
        try (Connection connection = getConnection(config)) {
            // 高斯 M/B 模式的 JDBC 元数据可能仍返回双引号，必须按当前物理会话选择标识符方言。
            String quote = (Objects.toString(connection.getMetaData().getIdentifierQuoteString(), "").trim());
            String[] requested = request.getColumns();
            var selected = new ArrayList<String>();
            for (String column : requested) selected.add(boundedSampleIdentifier(column, quote, false));
            var tableParts = DdlDialect.names(request.getTableName());
            String table = tableParts.stream().map(part -> boundedSampleIdentifier(part.value(), quote, false))
                    .collect(java.util.stream.Collectors.joining("."));
            if (tableParts.size() == 1 && config.getSchema() != null && !config.getSchema().isBlank()) {
                table = boundedSampleIdentifier(DdlDialect.single(config.getSchema()), quote, false) + "." + table;
            }
            var arguments = new ArrayList<Object>();
            var predicates = new ArrayList<String>();
            if (keyColumn != null) {
                String key = boundedSampleIdentifier(keyColumn, quote, false);
                for (Object value : keys) {
                    if (value == null || !(value instanceof String || value instanceof Number || value instanceof Boolean)) {
                        throw new IllegalArgumentException("字典键须为非空标量");
                    }
                }
                predicates.add(key + " IN (" + String.join(",", Collections.nCopies(keys.size(), "?")) + ")");
                arguments.addAll(keys);
                for (Map<String,Object> filter : filters) {
                    String field = boundedSampleIdentifier(Objects.toString(filter.get("field"), ""), quote, false);
                    String operator = Objects.toString(filter.get("operator"), "=").trim().toUpperCase(Locale.ROOT);
                    Object value = filter.get("value");
                    if (operator.equals("IS NULL") || operator.equals("IS NOT NULL")) {
                        predicates.add(field + " " + operator);
                    } else if (List.of("=", "!=", "<>", ">", ">=", "<", "<=", "LIKE").contains(operator)) {
                        if (value == null) {
                            if (!List.of("=", "!=", "<>").contains(operator)) throw new IllegalArgumentException("空值比较无效");
                            predicates.add(field + (operator.equals("=") ? " IS NULL" : " IS NOT NULL"));
                        } else {
                            if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) throw new IllegalArgumentException("字典条件值须为标量");
                            predicates.add(field + " " + operator + " ?"); arguments.add(value);
                        }
                    } else if (List.of("IN", "NOT IN").contains(operator) && value instanceof List<?> values
                            && !values.isEmpty() && values.size() <= 100) {
                        for (Object item : values) if (!(item instanceof String || item instanceof Number || item instanceof Boolean)) throw new IllegalArgumentException("字典条件集合值无效");
                        predicates.add(field + " " + operator + " (" + String.join(",", Collections.nCopies(values.size(), "?")) + ")");
                        arguments.addAll(values);
                    } else throw new IllegalArgumentException("不支持该字典条件操作符");
                }
            }
            String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
            // Some Hive drivers do not implement read-only flags; the only executed statement is a generated SELECT.
            boolean oldReadOnly = false;
            boolean readOnlyChanged = false;
            try {
                oldReadOnly = connection.isReadOnly();
                if (!oldReadOnly) { connection.setReadOnly(true); readOnlyChanged = true; }
            } catch (java.sql.SQLFeatureNotSupportedException unsupported) { /* Generated SELECT remains read-only. */ }
            // SQL 自身设行数上限，不能只依赖各厂商实现不一致的 setMaxRows；所有值仍使用绑定参数。
            String query = "SELECT " + String.join(",", selected) + " FROM " + table + where;
            int limit = request.getSampleSize();
            String boundedQuery = switch (config.getEffectiveDatabaseType()) {
                case ORACLE, DAMENG -> "SELECT * FROM (" + query + ") bounded_sample WHERE ROWNUM <= " + limit;
                
                
                case GBASE8S -> query.replaceFirst("^SELECT ", "SELECT FIRST " + limit + " ");
                default -> query + " LIMIT " + limit;
            };
            try (var statement = connection.prepareStatement(boundedQuery)) {
                for (int index = 0; index < arguments.size(); index++) statement.setObject(index + 1, arguments.get(index));
                statement.setQueryTimeout(30);
                // 可选 JDBC 提示不支持时由 SQL 上限兜底；查询超时设置仍必须成功，不吞认证或网络错误。
                try { statement.setMaxRows(limit); } catch (java.sql.SQLFeatureNotSupportedException unsupported) { }
                try { statement.setFetchSize(Math.min(100, limit)); } catch (java.sql.SQLFeatureNotSupportedException unsupported) { }
                try (var rows = statement.executeQuery()) {
                    var metadata = rows.getMetaData();
                    var types = new ArrayList<String>();
                    for (int index = 1; index <= requested.length; index++) types.add(metadata.getColumnTypeName(index));
                    result.setColumnNames(List.of(requested));
                    result.setColumnTypes(types);
                    while (data.size() < request.getSampleSize() && rows.next()) {
                        var row = new LinkedHashMap<String,Object>();
                        for (int index = 1; index <= requested.length; index++) {
                            Object value = JdbcPreviewValues.read(rows, index,
                                    JdbcPreviewValues.isLocalTimestamp(config.getEffectiveDatabaseType(), types.get(index - 1)));
                            if (value instanceof java.sql.Clob clob) {
                                if (clob.length() > 65536) throw new IllegalArgumentException("采样字段超出单值预算");
                                value = clob.getSubString(1, (int) clob.length());
                            } else if (value instanceof java.sql.Blob blob) {
                                if (blob.length() > 65536) throw new IllegalArgumentException("采样字段超出单值预算");
                                value = Base64.getEncoder().encodeToString(blob.getBytes(1, (int) blob.length()));
                            } else if (value instanceof byte[] bytes) value = Base64.getEncoder().encodeToString(bytes);
                            estimatedBytes += value == null ? 0 : String.valueOf(value).length() * 2L + 32;
                            if (estimatedBytes > 8 * 1024 * 1024) throw new IllegalArgumentException("采样数据超出8MiB预算");
                            row.put(requested[index - 1], JdbcValueNormalizer.normalize(value));
                        }
                        data.add(row);
                    }
                }
            } finally {
                if (readOnlyChanged) connection.setReadOnly(oldReadOnly);
            }
        } catch (Exception failure) {
            {}
            throw new IllegalStateException("有界数据读取失败", failure);
        }
        result.setData(data);
        result.setActualSize(data.size());
        result.setTotalCount(null);
        return result;
    }

    private static String boundedSampleIdentifier(String value, String quote, boolean qualified) {
        if (value == null || value.isBlank() || value.length() > 512 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("物理字段或表名称无效");
        }
        var parts = new ArrayList<String>();
        for (String part : qualified ? value.split("\\.", -1) : new String[]{value}) {
            if (part.isBlank()) throw new IllegalArgumentException("物理名称包含空段");
            if (quote.isBlank()) {
                if (!part.matches("[\\p{L}\\p{N}_$#]+")) throw new IllegalArgumentException("驱动未提供安全标识符引号");
                parts.add(part);
            } else {
                String end = quote.equals("[") ? "]" : quote;
                parts.add(quote + part.replace(end, end + end) + end);
            }
        }
        return String.join(".", parts);
    }

    @Override
    public List<TableInfo> getTableDirectory(DataSourceConfig config) {
        String scope = DdlDialect.scope(config);
        boolean catalogScope = switch (DdlDialect.family(config.getEffectiveDatabaseType())) {
            case MYSQL -> true;
            default -> false;
        };
        String catalog = (catalogScope) ? config.getDatabase() : null;
        String schema = catalogScope ? null : scope;
        try (Connection connection = getConnection(config)) {
            var metadata = connection.getMetaData();
            String escape = metadata.getSearchStringEscape();
            String schemaPattern = schema;
            if (schemaPattern != null && escape != null && !escape.isEmpty())
                schemaPattern = schemaPattern.replace(escape,escape+escape).replace("_",escape+"_").replace("%",escape+"%");
            List<TableInfo> result = new ArrayList<>();
            // One JDBC metadata operation per datasource. Never enrich each returned table.
            try (ResultSet rows = metadata.getTables(catalog,schemaPattern,"%",new String[]{"TABLE","BASE TABLE"})) {
                while (rows.next()) {
                    String actualScope = rows.getString(catalogScope ? "TABLE_CAT" : "TABLE_SCHEM");
                    if (catalogScope && (actualScope == null || actualScope.isBlank())) actualScope = rows.getString("TABLE_SCHEM");
                    if (actualScope != null && !actualScope.isBlank() && !actualScope.equalsIgnoreCase(scope)) continue;
                    var table = new TableInfo(); table.setTableName(rows.getString("TABLE_NAME"));
                    table.setSchemaName(actualScope == null || actualScope.isBlank() ? scope : actualScope); result.add(table);
                }
            }
            return result;
        } catch (Exception error) {
            throw new IllegalStateException("目标表目录读取失败，请检查连接或元数据权限",error);
        }
    }

    private static final int DEFAULT_CONNECTION_TIMEOUT_SECONDS = 30;
    private static final String DEFAULT_MYSQL_PARAMS = "useSSL=false&serverTimezone=GMT%2B8&allowPublicKeyRetrieval=true";

    /**
     * 达梦内置模式不允许承载业务表。物化建表使用管理员账号时，如果没有明确
     * 配置业务 Schema，极易因默认模式落到这些系统模式而导致 DDL 失败。
     */
    private static final Set<String> DAMENG_SYSTEM_SCHEMAS = Set.of(
            "SYS", "SYSTEM", "SYSDBA", "SYSAUDITOR", "SYSSSO", "SYSJOB", "SYSDATE",
            "SYSCONSOLE", "SYSDBO", "CTISYS", "DBA", "INFORMATION_SCHEMA"
    );

    /**
     * 仅对 JDBC 类型使用连接池（MongoDB 等非 JDBC 不经过此类）
     */
    // 与已登记驱动和 URL 类型保持一致，避免 MariaDB、Db2 等已支持类型在借连接前被旧白名单拒绝。
    private static final Set<DatabaseType> JDBC_TYPES = Arrays.stream(DatabaseType.values())
            .filter(DatabaseType::isRelational).collect(java.util.stream.Collectors.toUnmodifiableSet());

    private static final Map<DatabaseType,String[]> DRIVER_JAR_PATTERNS=Map.of(
        DatabaseType.MYSQL,new String[]{"mysql-connector","mysql"},
        DatabaseType.ORACLE,new String[]{"ojdbc"},
        DatabaseType.DAMENG,new String[]{"DmJdbcDriver","dm"},
        DatabaseType.GBASE8A,new String[]{"gbase8a-driver","gbase"},
        DatabaseType.GBASE8S,new String[]{"gbasedbt-jdbc"});

    private static final Set<String> REGISTERED_EXTERNAL_DRIVERS = ConcurrentHashMap.newKeySet();
    private static final Map<String,Driver> EXTERNAL_DRIVER_INSTANCES = new ConcurrentHashMap<>();

    /**
     * 连接池缓存：按数据源配置键复用 HikariDataSource，避免每次新建连接池导致连接耗尽
     */
    private static final Cache<String, HikariDataSource> DATA_SOURCE_CACHE = CacheBuilder.newBuilder()
            .maximumSize(200)
            .expireAfterAccess(30, TimeUnit.MINUTES)
            .removalListener(notification -> {
                Object v = notification.getValue();
                if (v instanceof HikariDataSource) {
                    try {
                        ((HikariDataSource) v).close();
                        log.debug("连接池已关闭: key={}", notification.getKey());
                    } catch (Exception e) {
                        log.warn("关闭连接池异常: {}", e.getMessage());
                    }
                }
            })
            .build();

    /**
     * 规范化字符串：null/空串统一为 ""，trim 避免因空格导致重复建池
     */
    private static String normalize(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.isEmpty() ? "" : t;
    }

    /**
     * 规范化 extraParams：按 & 分割后排序，避免同参不同序导致重复建池
     */
    private static String canonicalizeParams(String extraParams) {
        String p = normalize(extraParams);
        if (p.isEmpty()) return "";
        if (p.startsWith("?")) {
            p = p.substring(1);
        }
        String[] parts = p.split("&");
        List<String> items = new ArrayList<>();
        for (String part : parts) {
            String it = normalize(part);
            if (!it.isEmpty()) items.add(it);
        }
        Collections.sort(items);
        return String.join("&", items);
    }

    private static String sha256Hex(String s) {
        if (s == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            // 极端情况下退化为 hashCode，避免阻断
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String redactKey(String key) {
        if (key == null) return null;
        // key 中包含 pwd=xxxx，日志输出时脱敏
        return key.replaceAll("\\|pwd=[^|]*", "|pwd=***");
    }

    /**
     * 将数据源配置补齐到“有效配置”，保证只传必要字段也能稳定命中同一连接池。
     * 不会修改入参对象。
     */
    private static DataSourceConfig effectiveConfig(DataSourceConfig config) {
        DataSourceConfig c = new DataSourceConfig();
        c.setDatabaseType(config.getDatabaseType());
        c.setResolvedSchema(config.getResolvedSchema());





        c.setConnectorProperties(config.getConnectorProperties());
        c.setHost(normalize(config.getHost()));
        c.setPort(config.getPort());
        c.setDatabase(normalize(config.getDatabase()));
        c.setCharset(config.getCharset());
        c.setNationalCharset(config.getNationalCharset());
        c.setUsername(normalize(config.getUsername()));
        c.setPassword(config.getPassword());
        c.setJdbcUrl(normalize(config.getJdbcUrl()));
        c.setJdbcProperties(JdbcDriverPropertyResolver.resolve(config.getJdbcProperties()));















        Integer timeout = config.getConnectionTimeout();
        c.setConnectionTimeout(timeout != null ? timeout : DEFAULT_CONNECTION_TIMEOUT_SECONDS);

        String schema = normalize(config.getSchema());
        if (c.getEffectiveDatabaseType() == DatabaseType.DAMENG) {
            // 达梦的 database（服务名）与 Schema 是两个概念。必须优先尊重用户
            // 显式填写的业务 Schema；旧数据未填写时才兼容使用 database/username。
            if (schema.isEmpty()) {
                schema = normalize(config.getDatabase());
            }
            if (schema.isEmpty()) {
                schema = c.getUsername().isEmpty() ? "" : c.getUsername().toUpperCase();
            }
        } else if (schema.isEmpty()) {
            if ((c.getEffectiveDatabaseType() == DatabaseType.ORACLE)) {
                schema = c.getUsername().isEmpty() ? "" : c.getUsername().toUpperCase();
            }
        }
        c.setSchema(schema);

        String extra = canonicalizeParams(config.getExtraParams());
        if (extra.isEmpty() && ((c.getEffectiveDatabaseType() == DatabaseType.MYSQL))) {
            extra = DEFAULT_MYSQL_PARAMS;
        }
        c.setExtraParams(extra.isEmpty() ? null : extra);
        return c;
    }

    private static void assertWritableDdlSchema(DataSourceConfig config) {
        if (config == null || config.getDatabaseType() != DatabaseType.DAMENG) {
            return;
        }
        String schema = normalize(config.getSchema());
        if (schema.isEmpty()) {
            throw new IllegalArgumentException("达梦目标数据源未配置业务模式（Schema），无法执行物化建表");
        }
        if (DAMENG_SYSTEM_SCHEMAS.contains(schema.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("达梦目标数据源的默认模式“" + schema
                    + "”是系统内部模式；请在数据源连接信息中配置可建表的业务 Schema 后重试");
        }
    }

    private static String escapeSqlStringLiteral(String s) {
        if (s == null) return "";
        return s.replace("'", "''");
    }

    private static String quoteIdent(String ident) {
        String v = normalizeIdentifierName(ident);
        if (v.isEmpty()) return "";
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    /**
     * 规范化标识符名称：
     * - 去除首尾空格
     * - 去除外层一到多层双引号
     * - 还原转义双引号
     */
    private static String normalizeIdentifierName(String ident) {
        String name = normalize(ident);
        if (name.isEmpty()) {
            return name;
        }
        while (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
            name = name.substring(1, name.length() - 1).trim();
        }
        return name.replace("\"\"", "\"");
    }

    private static String normalizeColumnNameForDdl(DatabaseType dbType, String columnName) {
        if (columnName == null || columnName.isBlank()) return "";
        String name = columnName.trim();
        if (name.startsWith("\"") || name.startsWith("`") || name.startsWith("[") || name.contains(".")) {
            var identifier = com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(name).getLast();
            if (identifier.quoted()) return com.linewell.dataelement.integration.metadata.ddl.DdlDialect.quote(dbType,identifier.value());
            name = identifier.value();
        }
        return DdlDialect.requiresQuoting(dbType,name) ? DdlDialect.quote(dbType,name) : name;
    }

    private static String normalizeTableNameForDdl(DatabaseType type, String tableName) {
        var name = com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(tableName).getLast();
        return name.quoted() ? com.linewell.dataelement.integration.metadata.ddl.DdlDialect.quote(type,name.value())
                : normalizeColumnNameForDdl(type,name.value());
    }

    /**
     * 建表脚本应在当前连接的默认 schema 中执行，展示和执行的表名、字段名均不携带用户名/schema 前缀。
     */
    private static String stripOwnerPrefix(String identifier) {
        if (identifier == null || identifier.isBlank()) return "";
        var name = com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(identifier).getLast();
        return name.quoted() ? "\"" + name.value().replace("\"", "\"\"") + "\"" : name.value();
    }

    private static String qualifyTable(DataSourceConfig cfg, String tableName) {
        String schema = normalize(cfg.getSchema());
        if (schema.isEmpty()) return quoteIdent(tableName);
        return quoteIdent(schema) + "." + quoteIdent(tableName);
    }

    /**
     * 针对生成 DDL 的字段类型做规范化，避免出现诸如 DATE(0)、TIMESTAMP(0) 这类语义不正确的类型。
     */
    private static String normalizeGeneratedColumnType(DatabaseType dbType, ColumnInfo col, String type) {
        return com.linewell.dataelement.integration.metadata.ddl.PortableColumnType.render(dbType, col, type);
    }

    private static String normalizeGeneratedDefaultValue(DatabaseType dbType, String columnName, String rawValue) {
        return com.linewell.dataelement.integration.metadata.ddl.PortableDefaultExpression.convert(rawValue, null, dbType).value();
    }

    /**
     * 生成连接池缓存键（包含密码指纹，不包含明文）。
     * 以“有效 JDBC URL + 用户名 + 驱动 + 超时 + 密码指纹”为主，避免同参不同序/缺省值导致重复建池；
     * 同时避免密码变更时误复用旧连接池。
     */
    private static String poolCacheKey(DataSourceConfig config) {
        DataSourceConfig c = effectiveConfig(config);
        String jdbcUrl = c.buildJdbcUrl();
        String pwdHashShort = sha256Hex(c.getPassword());
        if (pwdHashShort.length() > 12) {
            pwdHashShort = pwdHashShort.substring(0, 12);
        }
        String securityProfile = sha256Hex(JdbcDriverPropertyResolver.resolve(c.getJdbcProperties()).toString());
        if (securityProfile.length() > 12) {
            securityProfile = securityProfile.substring(0, 12);
        }
        return String.join("|",
                "type=" + c.getDatabaseType().name(),
                "driver=" + normalize(c.getJdbcDriverClass()),
                "url=" + jdbcUrl,
                "user=" + normalize(c.getUsername()),
                "timeout=" + String.valueOf(c.getConnectionTimeout() != null ? c.getConnectionTimeout() : DEFAULT_CONNECTION_TIMEOUT_SECONDS),
                "pwd=" + pwdHashShort,
                "security=" + securityProfile
        );
    }

    /**
     * 获取或创建 HikariDataSource。同一 key 在并发下也只会创建一次（Guava Cache.get 保证）。
     */
    private static HikariDataSource getOrCreateDataSource(DataSourceConfig config) {
        DataSourceConfig c = effectiveConfig(config);
        String key = poolCacheKey(c);
        try {
            return DATA_SOURCE_CACHE.get(key, () -> createHikariDataSource(c, key));
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new RuntimeException("获取连接池失败: " + cause.getMessage(), cause);
        }
    }

    /**
     * 创建新的 HikariDataSource（连接池），供缓存使用
     */
    private static HikariDataSource createHikariDataSource(DataSourceConfig config, String key) {
        int connectionTimeoutSeconds = config.getConnectionTimeout() != null
                ? config.getConnectionTimeout()
                : DEFAULT_CONNECTION_TIMEOUT_SECONDS;
        long connectionTimeoutMillis = connectionTimeoutSeconds * 1000L;
        String driverClass = config.getJdbcDriverClass();
        boolean driverVisible = ensureDriverVisible(config, driverClass);

        HikariConfig hikariConfig = new HikariConfig();
        String readUrl = com.linewell.dataelement.integration.metadata.jdbc.MySqlIntegerReadPolicy.url(config.buildJdbcUrl());
        hikariConfig.setJdbcUrl(readUrl);
        hikariConfig.setUsername(config.getUsername());
        hikariConfig.setPassword(config.getPassword());
        {}
        JdbcDriverPropertyResolver.resolve(config.getJdbcProperties()).forEach(
                hikariConfig::addDataSourceProperty);
        {}
        if (driverVisible && driverClass != null && !driverClass.isBlank()) {
            hikariConfig.setDriverClassName(driverClass);
        }
        hikariConfig.setPoolName("metaUtil-" + Integer.toHexString(key.hashCode()));
        hikariConfig.setMaximumPoolSize(10);
        hikariConfig.setMinimumIdle(1);
        hikariConfig.setConnectionTimeout(connectionTimeoutMillis);
        applyDriverTimeouts(hikariConfig, config.getEffectiveDatabaseType(), connectionTimeoutSeconds, connectionTimeoutMillis);
        if (!driverVisible) {
            Driver selected = EXTERNAL_DRIVER_INSTANCES.get(externalDriverKey(config,driverClass));
            if (selected != null) hikariConfig.setDataSource(new VendorDriverDataSource(selected,readUrl,
                    config.getUsername(),config.getPassword(),hikariConfig.getDataSourceProperties()));
        }
        hikariConfig.setIdleTimeout(600000L);
        hikariConfig.setMaxLifetime(1800000L);
        HikariDataSource ds = new HikariDataSource(hikariConfig);
        log.debug("新建连接池: key={}", redactKey(key));
        return ds;
    }

    /**
     * Hikari 的 connectionTimeout 只限制“等待连接池返回连接”的时长，不能可靠中断 JDBC 驱动底层建连。
     * 因此同步配置各驱动自己的网络超时，避免目标地址不可达时被操作系统重试拖到数分钟。
     */
    /**
     * Ensure a JDBC driver can be used by Hikari. Drivers on the application
     * classpath are used directly; vendor jars under deploy/nifi/drivers are
     * registered with DriverManager on demand.
     */
    private static boolean ensureDriverVisible(DataSourceConfig config, String driverClass) {
        DatabaseType databaseType = config.getDatabaseType();
        if (driverClass == null || driverClass.isBlank()) {
            return false;
        }
        try {
            Class.forName(driverClass);
            return true;
        } catch (ClassNotFoundException ignored) {
            return registerExternalDriver(config, driverClass);
        }
    }

    /** Reuse the selected GaussDB product's driver, including an externally loaded openGauss client. */
    

    /** Open-source Hive must never fall back to an MRS driver with the same class name. */
    

    private static boolean registerExternalDriver(DataSourceConfig config, String driverClass) {
        DatabaseType databaseType = config.getDatabaseType();
        File jar = findDriverJar(config);
        String cacheKey = externalDriverKey(config,driverClass);
        if (REGISTERED_EXTERNAL_DRIVERS.contains(cacheKey)) {
            return false;
        }
        if (jar == null) {
            {}
            log.warn("未找到 {} 的外部 JDBC 驱动 jar，driverClass={}", databaseType, driverClass);
            return false;
        }
        try {
            URLClassLoader classLoader = (new URLClassLoader(new URL[]{jar.toURI().toURL()}, Thread.currentThread().getContextClassLoader()));
            Class<?> driverType = Class.forName(driverClass, true, classLoader);
            Driver driver = (Driver) driverType.getDeclaredConstructor().newInstance();
            {}
            DriverManager.registerDriver(new DriverShim(driver));
            EXTERNAL_DRIVER_INSTANCES.put(cacheKey,driver);
            REGISTERED_EXTERNAL_DRIVERS.add(cacheKey);
            log.info("已加载外部 JDBC 驱动: type={}, jar={}, class={}", databaseType, jar.getAbsolutePath(), driverClass);
            // Do not set Hikari's driverClassName for a child-loader driver:
            // DriverManager discovers the registered DriverShim without asking the
            // application class loader to resolve this vendor class again.
            return false;
        } catch (Exception e) {
            {}
            log.warn("加载外部 JDBC 驱动失败: type={}, driverClass={}, jar={}, error={}",
                    databaseType, driverClass, jar.getAbsolutePath(), e.getMessage());
            return false;
        }
    }

    private static String externalDriverKey(DataSourceConfig config,String driverClass) {
        File jar=findDriverJar(config);
        return config.getDatabaseType().name()+"|"+driverClass+"|"+(jar==null?"":jar.getAbsolutePath());
    }

    /** Bind the selected vendor instance; two openGauss drivers may accept the same URL. */
    static final class VendorDriverDataSource implements javax.sql.DataSource {
        private final Driver driver;
        private final String url,username,password;
        private final java.util.Properties properties=new java.util.Properties();
        VendorDriverDataSource(Driver driver,String url,String username,String password,java.util.Properties properties) {
            this.driver=driver;this.url=url;this.username=username;this.password=password;
            properties.forEach((key,value)->this.properties.setProperty(key.toString(),value.toString()));
        }
        @Override public Connection getConnection() throws SQLException{return getConnection(username,password);}
        @Override public Connection getConnection(String user,String credential) throws SQLException {
            var values=new java.util.Properties();values.putAll(properties);
            if(user!=null)values.setProperty("user",user);if(credential!=null)values.setProperty("password",credential);
            Connection connection=driver.connect(url,values);
            if(connection==null)throw new SQLException("所选 JDBC 驱动不接受当前连接协议");
            return connection;
        }
        @Override public java.io.PrintWriter getLogWriter(){return null;}
        @Override public void setLogWriter(java.io.PrintWriter writer){}
        @Override public void setLoginTimeout(int seconds){}
        @Override public int getLoginTimeout(){return 0;}
        @Override public java.util.logging.Logger getParentLogger(){return java.util.logging.Logger.getLogger("jdbc");}
        @Override public <T>T unwrap(Class<T> type)throws SQLException{if(type.isInstance(this))return type.cast(this);throw new SQLException("不支持的 JDBC unwrap");}
        @Override public boolean isWrapperFor(Class<?> type){return type.isInstance(this);}
    }

    private static File findDriverJar(DataSourceConfig config) {
        DatabaseType databaseType = config.getDatabaseType();
        String[] patterns = ((DRIVER_JAR_PATTERNS.get(databaseType)));
        if (patterns == null || patterns.length == 0) {
            return null;
        }
        String configured = System.getProperty("data-elements.jdbc.driver-directory", System.getenv("JDBC_DRIVER_DIRECTORY"));
        File dir = configured == null || configured.isBlank()
                ? new File(System.getProperty("user.dir"), "deploy/nifi/drivers") : new File(configured);
        if (!dir.isDirectory()) {
            dir = new File(System.getProperty("user.dir"), "data-elements/deploy/nifi/drivers");
        }
        File[] files = dir.isDirectory() ? dir.listFiles((d, name) -> name.toLowerCase(Locale.ROOT).endsWith(".jar")) : null;
        if (files == null) {
            return null;
        }
        for (String pattern : patterns) {
            String lowerPattern = pattern.toLowerCase(Locale.ROOT);
            for (File file : files) {
                if ((file.getName().toLowerCase(Locale.ROOT).contains(lowerPattern))
                        && containsDriver(file, config.getJdbcDriverClass())) {
                    return file;
                }
            }
        }
        {}
        return null;
    }

    private static boolean containsDriver(File jar, String driverClass) {
        try (var archive = new java.util.zip.ZipFile(jar)) {
            return archive.getEntry(driverClass.replace('.', '/') + ".class") != null;
        } catch (java.io.IOException error) { return false; }
    }

    

    

    /**
     * MRS ships Hive/Hadoop/ZooKeeper as one compatible set.  The application also
     * bundles generic Hive dependencies, therefore the MRS package must resolve its
     * own classes first while JDBC interfaces continue to come from the parent JVM.
     */
    

    private static final class DriverShim implements Driver {
        private final Driver delegate;

        private DriverShim(Driver delegate) {
            this.delegate = delegate;
        }

        @Override
        public Connection connect(String url, java.util.Properties info) throws SQLException {
            return delegate.connect(url, info);
        }

        @Override
        public boolean acceptsURL(String url) throws SQLException {
            return delegate.acceptsURL(url);
        }

        @Override
        public java.sql.DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties info) throws SQLException {
            return delegate.getPropertyInfo(url, info);
        }

        @Override
        public int getMajorVersion() {
            return delegate.getMajorVersion();
        }

        @Override
        public int getMinorVersion() {
            return delegate.getMinorVersion();
        }

        @Override
        public boolean jdbcCompliant() {
            return delegate.jdbcCompliant();
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }
    }

    private static void applyDriverTimeouts(
            HikariConfig hikariConfig,
            DatabaseType databaseType,
            int connectionTimeoutSeconds,
            long connectionTimeoutMillis
    ) {
        switch (databaseType) {
            case ORACLE:
            
            case MYSQL:
            
            case GBASE8A:
                hikariConfig.addDataSourceProperty("connectTimeout", connectionTimeoutMillis);
                hikariConfig.addDataSourceProperty("socketTimeout", 60000);
                break;
            
            
            
            
            
            default:
                // 其他驱动继续使用 Hikari 的连接池超时，避免传入驱动不支持的属性。
                break;
        }
    }

    /**
     * 从连接池获取数据库连接；调用方须在 try-with-resources 中关闭 connection，连接将归还池内。
     */
    public Map<String,Object> getPartitionInfo(DataSourceConfig config,String tableName) {
        return getPartitionInfo(config,tableName,"verified");
    }
    @Override
    public Map<String,Object> getPartitionInfo(DataSourceConfig config,String tableName,String mode) {
        // 只读目录探查使用短建连预算，不改变调用方配置或普通采集/建表连接池。
        DataSourceConfig bounded=effectiveConfig(config);
        bounded.setConnectionTimeout(Math.min(3,Math.max(1,bounded.getConnectionTimeout())));
        try(Connection connection=getConnection(bounded)) {
            int previousTimeout=0;
            boolean changed=false;
            try {
                previousTimeout=connection.getNetworkTimeout();
                connection.setNetworkTimeout(Runnable::run,8_000);
                changed=true;
            } catch(java.sql.SQLException | UnsupportedOperationException unsupported) { /* 旧驱动仍使用共享SQL截止时间。 */ }
            try { return com.linewell.dataelement.integration.metadata.ddl.PartitionMetadataReader.read(connection,bounded,tableName,mode); }
            finally {
                if(changed)try { connection.setNetworkTimeout(Runnable::run,previousTimeout); }
                catch(java.sql.SQLException unavailable) { /* 连接关闭时交给连接池丢弃，不能覆盖已经取得的目录事实。 */ }
            }
        } catch(Exception failure) {
            return Map.of("status","unknown","message","来源分区探查未完成，请核对连接及分区目录权限；可手工配置或取消分区");
        }
    }

    protected Connection getConnection(DataSourceConfig config) throws Exception {
        if (config.getDatabaseType() == null || !JDBC_TYPES.contains(config.getDatabaseType())) {
            throw new IllegalArgumentException("不支持的数据库类型或非 JDBC 类型: " + config.getDatabaseType());
        }
        HikariDataSource dataSource = getOrCreateDataSource(config);
        return dataSource.getConnection();
    }

    /** 仅 Hive 数据读取需避免外部文件写入后的陈旧统计/缓存，其他 JDBC 方言无额外 SQL。 */
    

    /**
     * 通用建表 DDL 生成：使用 ColumnInfo 中的 columnType / dataType 等信息拼装 ANSI 风格 DDL。
     * 具体数据库若有差异，可在各自实现类中覆盖。
     */
    @Override
    public String generateCreateTableDdl(DataSourceConfig config, String tableName, List<ColumnInfo> columns, String tableComment) {
        if (tableName == null || tableName.trim().isEmpty()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("字段列表不能为空");
        }

        DataSourceConfig cfg = config != null ? effectiveConfig(config) : null;
        DatabaseType dbType = cfg != null ? cfg.getEffectiveDatabaseType() : null;

        // 兼容：若无 config，退化为无注释的通用 DDL
        if (dbType == null) {
            return generateCreateTableDdl(tableName, columns, tableComment);
        }

        // Direct generation and Magic materialization share the same capacity conversion.
        // Prepared target columns are marked server-side, so byte/UTF-16 expansion is idempotent.
        @SuppressWarnings("unchecked")
        List<ColumnInfo> prepared=(List<ColumnInfo>)new com.linewell.dataelement.integration.metadata.ddl.PortableDdlConverter().prepare(columns,cfg).get("columns");
        columns=prepared;

        String tableCmt = normalize(tableComment);

        // 1) 生成 CREATE TABLE 主体
        StringBuilder ddl = new StringBuilder();
        String createTableName = normalizeTableNameForDdl(dbType, tableName);
        ddl.append("CREATE TABLE ").append(createTableName).append(" (\n");

        List<String> pkColumns = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            ColumnInfo col = columns.get(i);
            if (col == null || normalize(col.getColumnName()).isEmpty()) {
                continue;
            }
            String name = Boolean.TRUE.equals(col.getQuotedIdentifier()) ? DdlDialect.quote(dbType,col.getColumnName())
                    : normalizeColumnNameForDdl(dbType, col.getColumnName());
            String type = normalize(col.getColumnType());
            if (type.isEmpty()) {
                type = normalize(col.getDataType());
            }
            if (type.isEmpty()) {
                throw new IllegalArgumentException("字段 " + name + " 的类型不能为空");
            }

            type = normalizeGeneratedColumnType(dbType, col, type);

            ddl.append("  ").append(name).append(" ").append(type);

            if (Boolean.TRUE.equals(col.getAutoIncrement()) && dbType == DatabaseType.DAMENG) {
                ddl.append(" AUTO_INCREMENT");
            } else if (Boolean.TRUE.equals(col.getAutoIncrement()) && dbType != null) {
                switch (com.linewell.dataelement.integration.metadata.ddl.DdlDialect.family(dbType)) {
                    
                    case ORACLE -> ddl.append(" GENERATED BY DEFAULT AS IDENTITY");
                    default -> { }
                }
            }
            if (Boolean.FALSE.equals(col.getNullable())) {
                ddl.append(" NOT NULL");
            }
            String defaultValue = normalizeGeneratedDefaultValue(dbType, name, col.getDefaultValue());
            if (defaultValue != null && !defaultValue.isEmpty()) {
                ddl.append(" DEFAULT ").append(defaultValue);
            }

            if (Boolean.TRUE.equals(col.getUnique()) && !Boolean.TRUE.equals(col.getPrimaryKey())) ddl.append(" UNIQUE");

            // MySQL 系支持 AUTO_INCREMENT
            if (com.linewell.dataelement.integration.metadata.ddl.DdlDialect.family(dbType) == com.linewell.dataelement.integration.metadata.ddl.DdlDialect.Family.MYSQL
                    && Boolean.TRUE.equals(col.getAutoIncrement())) {
                ddl.append(" AUTO_INCREMENT");
            }

            // 列注释
            String colCmt = normalize(col.getColumnComment());
            if (!colCmt.isEmpty()) {
                switch (dbType) {
                    case MYSQL:
                    
                    case GBASE8A:
                    
                    
                    
                    
                    
                    
                    default:
                        // 其余库使用 COMMENT ON COLUMN 语句在后面追加
                        break;
                }
            }

            if (Boolean.TRUE.equals(col.getPrimaryKey())) {
                pkColumns.add(name);
            }

            // 后面还会追加 PK 约束时，这里需要逗号
            if (i < columns.size() - 1 || !pkColumns.isEmpty()) {
                ddl.append(",");
            }
            ddl.append("\n");
        }

        if (!pkColumns.isEmpty()) {
            ddl.append("  PRIMARY KEY (")
                    .append(String.join(", ", pkColumns))
                    .append(")\n");
        }

        ddl.append(")");

        // 表注释（MySQL/Hive 可内联）
        if (!tableCmt.isEmpty()) {
            if (((((((dbType == DatabaseType.MYSQL)
                    || dbType == DatabaseType.GBASE8A)))))) {
                ddl.append(" COMMENT='").append(escapeSqlStringLiteral(tableCmt)).append("'");
            } else {}
        }
        if (java.util.Set.of(DatabaseType.MYSQL).contains(dbType)) {
            String charset=cfg.getCharset()==null||cfg.getCharset().isBlank()?"utf8mb4":cfg.getCharset().trim();
            if(java.util.Set.of("UTF-8","UTF_8","AL32UTF8").contains(charset.toUpperCase(Locale.ROOT)))charset="utf8mb4";
            if(!charset.matches("[A-Za-z0-9_]+"))throw new IllegalArgumentException("目标字符集名称无效");
            ddl.append(" DEFAULT CHARACTER SET ").append(charset);
        }
        ddl.append(";\n");

        // 2) 追加 COMMENT ON（PG/KingBase/GaussDB/Oracle/达梦/OceanBase(Oracle)）
        boolean useCommentOn = switch (dbType) {
            case ORACLE, DAMENG -> true;
            default -> false;
        };

        if (useCommentOn) {
            // Reuse the exact identifier form from CREATE TABLE. Quoting an
            // unquoted lower-case Oracle name here would look up a different,
            // lower-case object and cause ORA-00942 after table creation.
            String qualifiedTable = normalizeTableNameForDdl(dbType, tableName);
            if (!tableCmt.isEmpty()) {
                ddl.append("COMMENT ON TABLE ").append(qualifiedTable)
                        .append(" IS '").append(escapeSqlStringLiteral(tableCmt)).append("';\n");
            }
            for (ColumnInfo col : columns) {
                if (col == null) continue;
                String colName = Boolean.TRUE.equals(col.getQuotedIdentifier()) ? DdlDialect.quote(dbType,col.getColumnName())
                        : normalizeColumnNameForDdl(dbType, col.getColumnName());
                String colCmt = normalize(col.getColumnComment());
                if (colName.isEmpty() || colCmt.isEmpty()) continue;
                ddl.append("COMMENT ON COLUMN ").append(qualifiedTable).append(".").append(colName)
                        .append(" IS '").append(escapeSqlStringLiteral(colCmt)).append("';\n");
            }
        }

        return ddl.toString();
    }

    /**
     * 旧签名：无 config 情况下生成不含注释的通用 DDL（兼容保留）。
     */
    @Override
    public String generateCreateTableDdl(String tableName, List<ColumnInfo> columns, String tableComment) {
        if (tableName == null || tableName.trim().isEmpty()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("字段列表不能为空");
        }

        StringBuilder ddl = new StringBuilder();
        if (tableComment != null && !tableComment.trim().isEmpty()) {
            ddl.append("-- ").append(tableComment.replace('\n', ' ')).append('\n');
        }

        ddl.append("CREATE TABLE ").append(tableName).append(" (\n");

        List<String> pkColumns = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            ColumnInfo col = columns.get(i);
            if (col.getColumnName() == null || col.getColumnName().trim().isEmpty()) {
                continue;
            }
            String name = normalizeColumnNameForDdl(null, col.getColumnName());
            String type = col.getColumnType();
            if (type == null || type.trim().isEmpty()) {
                type = col.getDataType();
            }
            if (type == null || type.trim().isEmpty()) {
                throw new IllegalArgumentException("字段 " + name + " 的类型不能为空");
            }

            type = normalizeGeneratedColumnType(null, col, type);

            ddl.append("  ").append(name).append(" ").append(type);

            if (Boolean.FALSE.equals(col.getNullable())) {
                ddl.append(" NOT NULL");
            }
            if (col.getDefaultValue() != null && !col.getDefaultValue().isEmpty()) {
                ddl.append(" DEFAULT ").append(col.getDefaultValue());
            }

            if (Boolean.TRUE.equals(col.getPrimaryKey())) {
                pkColumns.add(name);
            }

            if (i < columns.size() - 1 || !pkColumns.isEmpty()) {
                ddl.append(",");
            }
            ddl.append("\n");
        }

        if (!pkColumns.isEmpty()) {
            ddl.append("  PRIMARY KEY (")
                    .append(String.join(", ", pkColumns))
                    .append(")\n");
        }

        ddl.append(");");
        return ddl.toString();
    }

    /**
     * 通用建表执行：直接执行传入的 DDL 语句。
     */
    public void createTable(DataSourceConfig config, String ddl) {
        if (ddl == null || ddl.trim().isEmpty()) {
            throw new IllegalArgumentException("DDL 语句不能为空");
        }
        DataSourceConfig effectiveConfig = effectiveConfig(config);
        assertWritableDdlSchema(effectiveConfig);
        try (Connection conn = getConnection(effectiveConfig);
             Statement stmt = conn.createStatement()) {
            com.linewell.dataelement.integration.metadata.ddl.CanvasTableDdl.validateIdentityVersion(ddl, effectiveConfig, conn);
            // 在执行 DDL 之前，根据不同数据库类型应用 schema / search_path / current_schema 等设置
            applySchemaForDdl(conn, effectiveConfig);
            List<String> statements = com.linewell.dataelement.integration.metadata.ddl.NativeDdlStatements.split(ddl);
            if (statements.isEmpty()) {
                throw new IllegalArgumentException("DDL 璇彞涓嶈兘涓虹┖");
            }
            for (String sql : statements) {
                stmt.execute(sql);
            }
        } catch (Exception e) {
            log.error("执行建表DDL失败: {}", e.getMessage(), e);
            throw new RuntimeException("执行建表DDL失败: " + e.getMessage(), e);
        }
    }

    /**
     * 针对建表等 DDL，在当前连接上应用合适的 schema 设置，使传入的 schema 参数在不同数据源下生效。
     * <p>
     * - PostgreSQL/KingBase/GaussDB: 使用 SET search_path TO "schema"
     * - Oracle/OceanBase(Oracle)/Dameng: 使用 ALTER SESSION SET CURRENT_SCHEMA = schema
     * - 其他数据库（MySQL/OceanBase(MySQL)/Hive 等）主要依赖 database，不使用 schema 参数
     */
    private void applySchemaForDdl(Connection conn, DataSourceConfig originalConfig) {
        DataSourceConfig config = effectiveConfig(originalConfig);
        String schema = normalize(config.getSchema());
        if (schema.isEmpty()) {
            return;
        }

        String applySql = null;
        DatabaseType type = config.getEffectiveDatabaseType();
        switch (type) {
            
            
            
            case ORACLE:
            
            case DAMENG:
                applySql = "ALTER SESSION SET CURRENT_SCHEMA = " + schema;
                break;
            default:
                // 其余类型暂不处理 schema（MySQL/Hive 等）
                break;
        }

        if (applySql == null) {
            return;
        }

        try (Statement stmt = conn.createStatement()) {
            stmt.execute(applySql);
            log.debug("建表前设置 schema 成功: type={}, schema={}", type, schema);
        } catch (Exception e) {
            // 不影响主流程，只记录告警
            log.warn("建表前设置 schema 失败: type={}, schema={}, msg={}", type, schema, e.getMessage());
        }
    }

    /**
     * 测试连接
     */
    @Override
    public boolean testConnection(DataSourceConfig config) {
        try (Connection conn = getConnection(config)) {
            return conn.isValid(5);
        } catch (Exception e) {
            log.error("连接测试失败: {}", e.getMessage(), e);
            throw new DataSourceConnectionException("数据源连接测试失败", e);
        }
    }

    /**
     * 格式化字节大小
     */
    protected String formatBytes(Long bytes) {
        if (bytes == null || bytes <= 0) {
            return "0 B";
        }

        String[] units = {"B", "KB", "MB", "GB", "TB", "PB"};
        int digitGroups = (int) (Math.log10(bytes) / Math.log10(1024));
        digitGroups = Math.min(digitGroups, units.length - 1);

        return String.format("%.2f %s",
                bytes / Math.pow(1024, digitGroups),
                units[digitGroups]);
    }

    /**
     * 执行抽样查询
     */
    protected SampleDataResult executeSampleQuery(DataSourceConfig config,
                                                  SampleRequest request,
                                                  String sql) {
        return executeSampleQuery(config, request, connection -> new SampleSql(sql, null));
    }

    @FunctionalInterface
    protected interface SampleSqlFactory {
        SampleSql build(Connection connection) throws Exception;
    }

    protected record SampleSql(String rowsSql, String countSql) {
        public SampleSql { }
    }

    /** 需要识别会话方言时，在执行预览的同一连接上生成 SQL，避免多节点/会话模式不一致。 */
    protected SampleDataResult executeSampleQuery(DataSourceConfig config, SampleRequest request, SampleSqlFactory factory) {
        SampleDataResult result = new SampleDataResult();
        result.setTableName(request.getTableName());
        result.setSampleSize(request.getSampleSize());
        result.setSampleMethod(request.getSampleMethod().name());

        List<Map<String, Object>> data = new ArrayList<>();
        List<String> columnNames = new ArrayList<>();
        List<String> columnTypes = new ArrayList<>();
        boolean countHandled = false;

        try (Connection conn = getConnection(config);
             Statement stmt = conn.createStatement()) {

            SampleSql query = factory.build(conn);

            {}
            try (ResultSet rs = stmt.executeQuery(query.rowsSql())) {

                ResultSetMetaData metaData = rs.getMetaData();
                int columnCount = metaData.getColumnCount();
                boolean[] localTimestamps = new boolean[columnCount];
                DatabaseType databaseType = config.getEffectiveDatabaseType();

                // 获取列信息
                for (int i = 1; i <= columnCount; i++) {
                    columnNames.add(metaData.getColumnName(i));
                    String columnType = metaData.getColumnTypeName(i);
                    columnTypes.add(columnType);
                    localTimestamps[i - 1] = JdbcPreviewValues.isLocalTimestamp(databaseType, columnType);
                }

                // 获取数据
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columnCount; i++) {
                        Object value = JdbcPreviewValues.read(rs, i, localTimestamps[i - 1]);
                        // 处理特殊类型
                        if (value instanceof java.sql.Clob) {
                            java.sql.Clob clob = (java.sql.Clob) value;
                            value = clob.getSubString(1, (int) Math.min(clob.length(), 1000));
                        } else if (value instanceof java.sql.Blob) {
                            value = "[BLOB DATA]";
                        } else if (value instanceof byte[]) {
                            value = "[BINARY DATA]";
                        }
                        row.put(columnNames.get(i - 1), JdbcValueNormalizer.normalize(value));
                    }
                    data.add(row);
                }
            }

            if (query.countSql() != null) {
                countHandled = true;
                try (Statement counter = conn.createStatement()) {
                    counter.setQueryTimeout(30);
                    try (ResultSet rows = counter.executeQuery(query.countSql())) {
                        result.setTotalCount(rows.next() ? rows.getLong(1) : 0L);
                    }
                } catch (Exception failure) {
                    // 可选总数失败不影响已经取得的预览记录。
                    log.warn("获取预览总数失败，保留样例数据");
                }
            }

        } catch (Exception e) {
            log.error("数据抽样失败: {}", e.getMessage(), e);
            throw new RuntimeException("数据抽样失败: " + e.getMessage(), e);
        }

        result.setColumnNames(columnNames);
        result.setColumnTypes(columnTypes);
        result.setData(data);
        result.setActualSize(data.size());

        // Hive 样例不附带全表计数；未知总数保留 null，不能以样例条数冒充总数。
        // 准确总数仍由独立行数/分页查询入口按原契约读取。
        if ((!countHandled)) {
            try {
                result.setTotalCount(getTableRowCount(config, request.getTableName()));
            } catch (Exception e) {
                log.warn("获取表记录数失败: {}", e.getMessage());
            }
        }

        return result;
    }

    /**
     * 校验 SQL 语句语法是否正确。
     * <p>
     * 根据不同数据库类型采用不同的校验策略：
     * <ul>
     *   <li>MySQL / OceanBase(MySQL)：使用 EXPLAIN 语法校验</li>
     *   <li>PostgreSQL / KingBase / GaussDB：使用 PREPARE 语法校验</li>
     *   <li>Oracle / OceanBase(Oracle) / 达梦：使用 EXPLAIN PLAN FOR 语法校验</li>
     *   <li>Hive：使用 EXPLAIN 语法校验</li>
     * </ul>
     * 对于 DDL 语句（CREATE/ALTER/DROP 等），统一使用 JDBC prepareStatement 进行语法校验。
     * </p>
     *
     * @param config 数据源配置
     * @param sql    待校验的 SQL 语句
     * @return 校验结果
     */
    @Override
    public SqlValidationResult validateSql(DataSourceConfig config, String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            return SqlValidationResult.failure("SQL 语句不能为空", null, null);
        }
        if (config == null || config.getDatabaseType() == null) {
            return SqlValidationResult.failure("数据源配置或数据库类型不能为空", null, null);
        }

        String trimmedSql = sql.trim();
        String sqlType = detectSqlType(trimmedSql);
        String dbTypeName = config.getDatabaseType().getDisplayName();

        // 非 JDBC 类型不支持
        if (!JDBC_TYPES.contains(config.getDatabaseType())) {
            return SqlValidationResult.failure("不支持的数据库类型: " + dbTypeName, sqlType, dbTypeName);
        }

        try (Connection conn = getConnection(config)) {
            // DDL 语句使用 prepareStatement 校验
            if (isDdlStatement(trimmedSql)) {
                return validateDdlSql(conn, trimmedSql, sqlType, dbTypeName);
            }
            // DML 语句根据数据库类型选择校验策略
            return validateDmlSql(conn, config, trimmedSql, sqlType, dbTypeName);
        } catch (Exception e) {
            log.warn("SQL 校验异常: dbType={}, sql={}, error={}", dbTypeName, trimmedSql, e.getMessage());
            return SqlValidationResult.failure("SQL 校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 检测 SQL 语句类型（SELECT / INSERT / UPDATE / DELETE / CREATE / ALTER / DROP / OTHER）
     */
    private String detectSqlType(String sql) {
        if (sql == null || sql.isEmpty()) return "UNKNOWN";
        String upper = sql.toUpperCase(Locale.ROOT).trim();
        // 去掉开头的注释
        while (upper.startsWith("--") || upper.startsWith("/*")) {
            if (upper.startsWith("--")) {
                int nl = upper.indexOf('\n');
                if (nl < 0) return "UNKNOWN";
                upper = upper.substring(nl + 1).trim();
            } else if (upper.startsWith("/*")) {
                int end = upper.indexOf("*/");
                if (end < 0) return "UNKNOWN";
                upper = upper.substring(end + 2).trim();
            }
        }
        if (upper.startsWith("SELECT")) return "SELECT";
        if (upper.startsWith("INSERT")) return "INSERT";
        if (upper.startsWith("UPDATE")) return "UPDATE";
        if (upper.startsWith("DELETE")) return "DELETE";
        if (upper.startsWith("CREATE")) return "CREATE";
        if (upper.startsWith("ALTER")) return "ALTER";
        if (upper.startsWith("DROP")) return "DROP";
        if (upper.startsWith("TRUNCATE")) return "TRUNCATE";
        if (upper.startsWith("WITH")) return "SELECT"; // CTE 视为 SELECT
        return "OTHER";
    }

    /**
     * 判断是否为 DDL 语句
     */
    private boolean isDdlStatement(String sql) {
        String upper = sql.toUpperCase(Locale.ROOT).trim();
        while (upper.startsWith("--") || upper.startsWith("/*")) {
            if (upper.startsWith("--")) {
                int nl = upper.indexOf('\n');
                if (nl < 0) return false;
                upper = upper.substring(nl + 1).trim();
            } else if (upper.startsWith("/*")) {
                int end = upper.indexOf("*/");
                if (end < 0) return false;
                upper = upper.substring(end + 2).trim();
            }
        }
        return upper.startsWith("CREATE") || upper.startsWith("ALTER")
                || upper.startsWith("DROP") || upper.startsWith("TRUNCATE");
    }

    /**
     * 校验 DDL 语句：使用 prepareStatement 进行语法校验（不会实际执行）
     */
    private SqlValidationResult validateDdlSql(Connection conn, String sql, String sqlType, String dbTypeName) {
        try {
            // 使用 prepareStatement 校验语法，不执行
            try (var ps = conn.prepareStatement(sql)) {
                // 仅 prepare，不执行
            }
            return SqlValidationResult.success(sqlType, dbTypeName);
        } catch (Exception e) {
            String msg = e.getMessage();
            log.debug("DDL 语法校验失败: {}", msg);
            return SqlValidationResult.failure("DDL 语法校验失败: " + msg, sqlType, dbTypeName);
        }
    }

    /**
     * 校验 DML 语句：根据不同数据库类型采用不同策略
     */
    private SqlValidationResult validateDmlSql(Connection conn, DataSourceConfig config,
                                               String sql, String sqlType, String dbTypeName) {
        DatabaseType dbType = config.getEffectiveDatabaseType();
        try {
            switch (dbType) {
                case MYSQL:
                
                
                
                
                
                case ORACLE:
                
                case DAMENG:
                    // Oracle 系使用 EXPLAIN PLAN FOR
                    return validateWithExplainPlan(conn, sql, sqlType, dbTypeName);
                default:
                    // 其他类型回退到 prepareStatement
                    return validateWithPrepareStatement(conn, sql, sqlType, dbTypeName);
            }
        } catch (Exception e) {
            log.debug("DML 语法校验异常: dbType={}, error={}", dbTypeName, e.getMessage());
            return SqlValidationResult.failure("SQL 语法校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 使用 EXPLAIN 校验（MySQL / Hive / OceanBase MySQL 模式）
     */
    private SqlValidationResult validateWithExplain(Connection conn, String sql,
                                                    String sqlType, String dbTypeName) {
        String explainSql = "EXPLAIN " + sql;
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(explainSql);
            return SqlValidationResult.success(sqlType, dbTypeName);
        } catch (Exception e) {
            return SqlValidationResult.failure("SQL 语法校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 使用 PREPARE 校验（PostgreSQL / KingBase / GaussDB）
     */
    private SqlValidationResult validateWithPrepare(Connection conn, String sql,
                                                    String sqlType, String dbTypeName) {
        String stmtName = "_metautil_validate_" + System.nanoTime();
        try (Statement stmt = conn.createStatement()) {
            // PREPARE 会解析 SQL 语法但不执行
            stmt.execute("PREPARE " + stmtName + " AS " + sql);
            // 校验通过后清理
            try {
                stmt.execute("DEALLOCATE PREPARE " + stmtName);
            } catch (Exception ignored) {
                // 清理失败不影响校验结果
            }
            return SqlValidationResult.success(sqlType, dbTypeName);
        } catch (Exception e) {
            return SqlValidationResult.failure("SQL 语法校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 使用 EXPLAIN PLAN FOR 校验（Oracle / OceanBase Oracle 模式 / 达梦）
     */
    private SqlValidationResult validateWithExplainPlan(Connection conn, String sql,
                                                        String sqlType, String dbTypeName) {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("EXPLAIN PLAN FOR " + sql);
            return SqlValidationResult.success(sqlType, dbTypeName);
        } catch (Exception e) {
            return SqlValidationResult.failure("SQL 语法校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 使用 prepareStatement 校验（通用回退方案）
     */
    private SqlValidationResult validateWithPrepareStatement(Connection conn, String sql,
                                                             String sqlType, String dbTypeName) {
        try (var ps = conn.prepareStatement(sql)) {
            // 仅 prepare，不执行
            return SqlValidationResult.success(sqlType, dbTypeName);
        } catch (Exception e) {
            return SqlValidationResult.failure("SQL 语法校验失败: " + e.getMessage(), sqlType, dbTypeName);
        }
    }

    /**
     * 构建列选择SQL
     */
    protected String buildColumnSelection(String[] columns) {
        if (columns == null || columns.length == 0) {
            return "*";
        }
        return String.join(", ", columns);
    }

    /**
     * 构建WHERE子句
     */
    protected String buildWhereClause(String whereClause) {
        if (whereClause == null || whereClause.trim().isEmpty()) {
            return "";
        }
        return " WHERE " + whereClause;
    }
}
