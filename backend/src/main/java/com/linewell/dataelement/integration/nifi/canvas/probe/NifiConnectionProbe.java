package com.linewell.dataelement.integration.nifi.canvas.probe;

import com.mysql.cj.MysqlType;
import com.linewell.dataelement.integration.metadata.explorer.impl.MySqlMetadataExplorer;
import com.linewell.dataelement.integration.metadata.model.dto.ColumnInfo;
import com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcDriverPropertyResolver;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcMetadataScope;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.script.exception.MagicScriptException;
import org.ssssssss.script.exception.MagicScriptRuntimeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.BufferedReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Map;
import java.util.Properties;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Protocol probes shared by NiFi and datasource registration. Magic owns request handling. */
@Component
@MagicModule("nifiConnectionProbe")
public class NifiConnectionProbe {

    
    private static final int JDBC_CONNECT_TIMEOUT_SECONDS = 30;
    private final Map<String, Driver> driverCache = new ConcurrentHashMap<>();

    private com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker datasourceFunctions;
    @org.springframework.beans.factory.annotation.Autowired
    public void setDatasourceFunctions(@org.springframework.context.annotation.Lazy com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker functions) { this.datasourceFunctions=functions; }

    /** Dispatches already-authorized datasource configuration; never logs connection inputs. */
    private <T> T datasourceConfig(String operation, Object... fields) {
        if (datasourceFunctions == null) throw new IllegalStateException("数据源连接配置服务未配置");
        var input = new java.util.LinkedHashMap<String,Object>();
        for (int i=0;i<fields.length;i+=2) input.put((String)fields[i],fields[i+1]);
        return datasourceFunctions.invokeForJava("nifi_datasource_config_v1", java.util.Map.of("operation",operation,"input",input));
    }

    public NifiConnectionProbe() {}

    public Map<String, Object> connect(String manifestKey, Map<String, Object> config) throws Exception {
        ResolvedJdbc r = resolve(manifestKey, config);
        long t0 = System.currentTimeMillis();
        Driver driver = loadProbeDriver(r, config, manifestKey);
        Properties props = new Properties();
        if (r.username != null) props.setProperty("user", r.username);
        if (r.password != null) props.setProperty("password", r.password);
        JdbcDriverPropertyResolver.apply(props, config);
        DriverManager.setLoginTimeout(JDBC_CONNECT_TIMEOUT_SECONDS);
        try (Connection conn = driver.connect(r.url, props)) {
            if (conn == null) {
                throw new IllegalArgumentException("Driver returned no connection (check JDBC URL or driver class)");
            }
            boolean valid = conn.isValid(15);
            String product;
            String version;
            try {
                product = conn.getMetaData().getDatabaseProductName();
                version = conn.getMetaData().getDatabaseProductVersion();
            } catch (SQLException ex) {
                product = "(unknown)";
                version = ex.getMessage();
            }
            long elapsed = System.currentTimeMillis() - t0;
            return Map.of(
                    "success", valid,
                    "url", r.url,
                    "product", product,
                    "version", version,
                    "elapsedMs", elapsed);
        }
    }

    public Map<String, Object> columns(String manifestKey, Map<String, Object> config, String table) throws Exception {
        ResolvedJdbc r = resolve(manifestKey, config);
        Driver driver = loadProbeDriver(r, config, manifestKey);
        Properties props = new Properties();
        if (r.username != null) props.setProperty("user", r.username);
        if (r.password != null) props.setProperty("password", r.password);
        JdbcDriverPropertyResolver.apply(props, config);
        DriverManager.setLoginTimeout(JDBC_CONNECT_TIMEOUT_SECONDS);
        try (Connection conn = driver.connect(r.url, props)) {
            if (conn == null) {
                throw new IllegalArgumentException("Driver returned no connection (check JDBC URL or driver class)");
            }
            ProbeTableName name = splitTableName(table);
            if (name.schema() == null) name = new ProbeTableName(metadataSchema(conn, config, manifestKey), name.table());
            List<Map<String, Object>> columns = readColumns(conn, name);
            if (columns.isEmpty()) {
                return Map.of(
                        "success", false,
                        "table", table,
                        "url", r.url,
                        "columns", columns,
                        "error", "未探查到字段,请确认表名、Schema 或当前用户权限");
            }
            return Map.of(
                    "success", true,
                    "table", table,
                    "url", r.url,
                    "columns", columns);
        }
    }

    /** MySQL protocol read for one already authorized, server-resolved datasource. */
    public Map<String, Object> mysqlColumnsByTable(Map<String, Object> registered, List<?> tables) throws SQLException {
        if (tables.isEmpty() || tables.size() > 100) {
            throw new IllegalArgumentException("单次须探查 1 至 100 张表");
        }
        String url = str(registered.get("jdbcURL"));
        if (!"mysql".equalsIgnoreCase(str(registered.get("dbType"))) || url == null || !url.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("批量字段探查需要已登记的 MySQL 连接");
        }
        Map<String, ProbeTableName> requested = new LinkedHashMap<>();
        for (Object item : tables) {
            if (!(item instanceof String table) || table.isBlank() || table.length() > 256) {
                throw new IllegalArgumentException("表名无效");
            }
            ProbeTableName name = splitTableName(table);
            if (name.table().isBlank()) throw new IllegalArgumentException("表名无效");
            requested.putIfAbsent(table.trim(), name);
        }
        Properties properties = new Properties();
        properties.setProperty("connectTimeout", "30000");
        properties.setProperty("socketTimeout", "30000");
        if (registered.get("username") != null) properties.setProperty("user", str(registered.get("username")));
        if (registered.get("password") != null) properties.setProperty("password", str(registered.get("password")));
        try (Connection conn = new com.mysql.cj.jdbc.Driver().connect(url, properties)) {
            if (conn == null) throw new SQLException("无法连接已登记的 MySQL 数据源");
            String catalog = conn.getCatalog();
            if (catalog == null || catalog.isBlank()) throw new IllegalArgumentException("登记连接缺少数据库名");
            return mysqlCatalogColumns(conn, catalog, requested);
        }
    }

    private static Map<String, Object> mysqlCatalogColumns(Connection conn, String catalog,
                                                            Map<String, ProbeTableName> requested) throws SQLException {
        for (ProbeTableName name : requested.values()) {
            if (name.schema() != null && !catalog.equals(name.schema())) {
                throw new IllegalArgumentException("表所属数据库与所选数据源不一致");
            }
        }
        List<String> tableNames = requested.values().stream().map(ProbeTableName::table).distinct().toList();
        var columnsByTable = MySqlMetadataExplorer.getColumnsInCatalog(conn, catalog, tableNames);
        List<Map<String, Object>> results = new ArrayList<>();
        for (var entry : requested.entrySet()) {
            var columns = columnsByTable.get(entry.getValue().table());
            if (columns.isEmpty()) {
                return Map.of("success", false, "error", entry.getKey() + ": 未探查到字段，请确认表名或当前用户权限");
            }
            results.add(Map.of("success", true, "table", entry.getKey(),
                    "columns", columns.stream().map(NifiConnectionProbe::mysqlProbeColumn).toList()));
        }
        return Map.of("success", true, "results", results);
    }

    private static Map<String, Object> mysqlProbeColumn(ColumnInfo column) {
        MysqlType type = MysqlType.getByName(column.getColumnType());
        String typeName = type.getName();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("columnName", column.getColumnName());
        result.put("columnComment", firstNonBlank(column.getColumnComment(), column.getColumnName()));
        result.put("dataType", jdbcTypeName(type.getJdbcType(), typeName));
        result.put("typeName", typeName);
        result.put("columnSize", column.getLength() > 0 ? column.getLength() : column.getPrecision());
        result.put("decimalDigits", column.getScale());
        result.put("nullable", column.getNullable());
        result.put("primaryKey", column.getPrimaryKey());
        result.put("ordinalPosition", column.getOrdinalPosition());
        result.put("defaultValue", column.getDefaultValue());
        return result;
    }

    public Map<String, Object> tables(String manifestKey, Map<String, Object> config, String keyword, int limit) throws Exception {
        ResolvedJdbc r = resolve(manifestKey, config);
        Driver driver = loadProbeDriver(r, config, manifestKey);
        Properties props = new Properties();
        if (r.username != null) props.setProperty("user", r.username);
        if (r.password != null) props.setProperty("password", r.password);
        JdbcDriverPropertyResolver.apply(props, config);
        DriverManager.setLoginTimeout(JDBC_CONNECT_TIMEOUT_SECONDS);
        try (Connection conn = driver.connect(r.url, props)) {
            if (conn == null) {
                throw new IllegalArgumentException("Driver returned no connection (check JDBC URL or driver class)");
            }
            List<Map<String, Object>> tables = readTables(conn, keyword, limit, metadataSchema(conn, config, manifestKey));
            return Map.of(
                    "success", true,
                    "url", r.url,
                    "tables", tables,
                    "total", tables.size());
        }
    }

    public Map<String, String> tableIdentifier(String table) {
        ProbeTableName name = splitTableName(table);
        return name.schema() == null ? Map.of("table", name.table()) : Map.of("schema", name.schema(), "table", name.table());
    }

    /** Unwrap script/reflective invocation errors while retaining the original protocol diagnostic. */
    public Map<String, Object> failure(Throwable error) {
        Throwable problem = error;
        while ((problem instanceof MagicScriptException || problem instanceof MagicScriptRuntimeException
                || problem instanceof InvocationTargetException) && problem.getCause() != null) {
            problem = problem.getCause();
        }
        boolean invalid = problem instanceof IllegalArgumentException;
        String message = problem.getMessage() != null ? problem.getMessage() : problem.getClass().getSimpleName();
        if (!invalid && problem.getCause() != null && problem.getCause().getMessage() != null) {
            message += " | cause: " + problem.getCause().getMessage();
        }
        return Map.of("invalid", invalid, "message", message);
    }

    

    

    

    

    

    

    /**
     * Magic API protects its exception detail behind a generic 500 message.
     * Convert known deployment and HiveServer2 diagnostics into an operator
     * action without returning file paths, Kerberos identities or stack traces
     * to the browser.
     */
    

    

    

    

    

    

    

    

    

    

    

    

    private Driver loadProbeDriver(ResolvedJdbc jdbc, Map<String,Object> config, String manifestKey)throws Exception {return loadDriver(jdbc.driverClass,jdbc.driverPath);}

    private Driver loadDriver(String driverClass, String driverPath) throws Exception {
        if (driverPath == null || driverPath.isBlank()) {
            try {
                // Prefer a bundled driver when the dependency is part of the backend artifact.
                return (Driver) Class.forName(driverClass).getDeclaredConstructor().newInstance();
            } catch (ClassNotFoundException missingBundledDriver) {
                // Vendor JDBC drivers are often supplied beside the service instead of Maven.
                File managedDriver = findManagedDriver(driverClass);
                if (managedDriver == null) {
                    throw new IllegalArgumentException(missingDriverMessage(driverClass), missingBundledDriver);
                }
                return loadDriver(driverClass, managedDriver.getAbsolutePath());
            }
        }
        File jar = new File(driverPath);
        if (!jar.isFile()) {
            throw new IllegalArgumentException("JDBC 驱动文件不存在: " + driverPath
                    + "(请检查后端服务器上的实际路径,该路径不是 NiFi 容器内的路径)");
        }
        String cacheKey = jar.getAbsolutePath() + "|" + driverClass;
        Driver cached = driverCache.get(cacheKey);
        if (cached != null) return cached;
        URLClassLoader cl = new URLClassLoader(
                new URL[]{jar.toURI().toURL()},
                NifiConnectionProbe.class.getClassLoader());
        Class<?> clazz = Class.forName(driverClass, true, cl);
        Driver driver = (Driver) clazz.getDeclaredConstructor().newInstance();
        driverCache.put(cacheKey, driver);
        return driver;
    }

    /**
     * Locate a managed vendor driver for backend-side probing. The NiFi container has
     * its own mounted directory and must receive the same driver separately.
     */
    private File findManagedDriver(String driverClass) {
        String fileName = switch (driverClass) {
            case "com.gbase.jdbc.Driver" -> "gbase-connector-java.jar";
            case "com.gbasedbt.jdbc.Driver" -> "gbasedbtjdbc.jar";

            default -> null;
        };
        if (fileName == null) {
            return null;
        }
        Path workDir = Path.of(System.getProperty("user.dir"));
        String configuredDirectory = System.getProperty("data-elements.jdbc.driver-directory", System.getenv("JDBC_DRIVER_DIRECTORY"));
        List<Path> candidates = List.of(
                Path.of(configuredDirectory == null || configuredDirectory.isBlank() ? workDir.toString() : configuredDirectory).resolve(fileName),
                workDir.resolve("deploy/nifi/drivers").resolve(fileName),
                workDir.resolve("data-elements/deploy/nifi/drivers").resolve(fileName));
        return candidates.stream()
                .filter(Files::isRegularFile)
                .map(Path::toFile)
                .findFirst()
                .orElse(null);
    }

    private String missingDriverMessage(String driverClass) {
        if ("com.gbase.jdbc.Driver".equals(driverClass)) {
            return "未找到 GBase 8a JDBC 驱动 " + driverClass
                    + "。请将官方驱动部署为 data-elements/deploy/nifi/drivers/gbase-connector-java.jar，"
                    + "并在 NiFi 容器中挂载为 /opt/nifi/nifi-current/lib/jdbc/gbase-connector-java.jar。";
        }
        if ("com.gbasedbt.jdbc.Driver".equals(driverClass)) {
            return "未找到 GBase 8s JDBC 驱动 " + driverClass
                    + "。请将驱动部署为 data-elements/deploy/nifi/drivers/gbasedbtjdbc.jar，"
                    + "并在 NiFi 容器中挂载为 /opt/nifi/nifi-current/lib/jdbc/gbasedbtjdbc.jar。";
        }
        return "未找到 JDBC 驱动 " + driverClass;
    }

        private ResolvedJdbc resolve(String manifestKey, Map<String, Object> c) {
        ResolvedJdbc r = new ResolvedJdbc();
        r.username = str(c.get("username"));
        r.password = str(c.get("password"));
        // The node's driverPath belongs to the NiFi container. Backend probe drivers
        // are resolved from the service classpath or deploy/nifi/drivers instead.
        r.driverPath = null;

        String jdbcManifest = manifestKey == null ? "" : manifestKey;
        switch (jdbcManifest) {
            case "source.mysql" -> {
                String host = req(c, "host");
                Object port = c.getOrDefault("port", 3306);
                String db = req(c, "database");
                String timezone = str(c.getOrDefault("serverTimezone", "Asia/Shanghai"));
                String useSsl = str(c.getOrDefault("useSSL", false));
                r.url = "jdbc:mysql://" + host + ":" + port + "/" + db
                    + "?useSSL=" + useSsl + "&serverTimezone=" + timezone + "&connectTimeout=30000&socketTimeout=30000&allowPublicKeyRetrieval=true";
                r.driverClass = "com.mysql.cj.jdbc.Driver";
            }
            case "source.oracle" -> {
                String host = req(c, "host");
                Object port = c.getOrDefault("port", 1521);
                String sid = req(c, "sid");
                // service-name style URL works for both SID and Service Name on modern drivers
                r.url = "jdbc:oracle:thin:@//" + host + ":" + port + "/" + sid;
                r.driverClass = "oracle.jdbc.OracleDriver";
            }
            case "source.dameng" -> {
                String host = req(c, "host");
                Object port = c.getOrDefault("port", 5236);
                String database = req(c, "database");
                String schema = str(c.get("defaultSchema"));
                String mode = str(c.getOrDefault("compatibleMode", "ORACLE"));
                r.url = "jdbc:dm://" + host + ":" + port + "/" + database
                        + "?compatibleMode=" + mode
                        + (schema != null && !schema.isBlank() ? "&schema=" + schema : "");
                r.driverClass = "dm.jdbc.driver.DmDriver";
            }
            case "source.gbase8a" -> {
                String host = req(c, "host");
                Object port = c.getOrDefault("port", 5258);
                String db = req(c, "database");
                r.url = "jdbc:gbase://" + host + ":" + port + "/" + db + "?characterEncoding=utf8";
                r.driverClass = "com.gbase.jdbc.Driver";
            }
            case "source.gbase8s" -> {
                String host = req(c, "host");
                Object port = c.getOrDefault("port", 9088);
                String db = req(c, "database");
                String serverName = req(c, "serverName");
                r.url = "jdbc:gbasedbt-sqli://" + host + ":" + port + "/" + db
                        + ":GBASEDBTSERVER=" + serverName
                        + ";DB_LOCALE=" + str(c.getOrDefault("dbLocale", "zh_CN.utf8"))
                        + ";CLIENT_LOCALE=" + str(c.getOrDefault("clientLocale", "zh_CN.utf8"));
                r.driverClass = "com.gbasedbt.jdbc.Driver";
            }
            case "sink.jdbc" -> {
                String dbType = str(c.getOrDefault("dbType", "MYSQL"));
                r.url = normalizeSinkJdbcUrl(req(c, "jdbcUrl"), dbType);
                r.driverClass = driverClassForDbType(dbType, r.url);
            }
            default -> throw new IllegalArgumentException("不支持测试连接的组件: " + manifestKey);
        }
        if (manifestKey.startsWith("source.")) r.url = com.linewell.dataelement.integration.metadata.jdbc.MySqlIntegerReadPolicy.url(r.url);
        return r;
    }

    

    static String metadataSchema(Connection connection, Map<String, Object> config, String manifestKey)throws SQLException {
        return JdbcMetadataScope.schema(connection,config,manifestKey);
    }

        private static String normalizeSinkJdbcUrl(String url, String dbType) {
        String type = dbType == null ? "MYSQL" : dbType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!isMysqlCompatible(type, url)) return url;
        String normalized = appendJdbcParamIfMissing(url, "useSSL", "false");
        normalized = appendJdbcParamIfMissing(normalized, "serverTimezone", "Asia/Shanghai");
        normalized = appendJdbcParamIfMissing(normalized, "connectTimeout", "30000");
        normalized = appendJdbcParamIfMissing(normalized, "socketTimeout", "30000");
        normalized = appendJdbcParamIfMissing(normalized, "allowPublicKeyRetrieval", "true");
        return normalized;
    }

    

    

    

    

    

    

    private static boolean isMysqlCompatible(String dbType,String url){return "MYSQL".equalsIgnoreCase(dbType)&&url!=null&&url.toLowerCase(Locale.ROOT).startsWith("jdbc:mysql:");}

    private static String appendJdbcParamIfMissing(String url, String key, String value) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (lower.matches(".*([?&])" + java.util.regex.Pattern.quote(key.toLowerCase(java.util.Locale.ROOT)) + "=.*")) {
            return url;
        }
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + key + "=" + value;
    }

    

    

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    private static int parseInt(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static ProbeTableName splitTableName(String raw) {
        String text = raw == null ? "" : raw.trim();
        int dot = text.indexOf('.');
        if (dot > 0 && dot < text.length() - 1) {
            return new ProbeTableName(unquoteIdentifier(text.substring(0, dot)),
                    unquoteIdentifier(text.substring(dot + 1)));
        }
        return new ProbeTableName(null, unquoteIdentifier(text));
    }

    private static String unquoteIdentifier(String value) {
        String text = value == null ? "" : value.trim();
        while (text.length() >= 2) {
            char first = text.charAt(0);
            char last = text.charAt(text.length() - 1);
            if ((first == '`' && last == '`') || (first == '"' && last == '"') || (first == '[' && last == ']')) {
                text = text.substring(1, text.length() - 1).trim();
            } else {
                break;
            }
        }
        return text;
    }

    private static List<Map<String, Object>> readColumns(Connection conn, ProbeTableName name) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = safeCatalog(conn);
        Set<String> primaryKeys = readPrimaryKeys(meta, catalog, name);
        List<Map<String, Object>> columns = queryColumns(meta, catalog, name);
        if (columns.isEmpty()) {
            ProbeTableName upper = new ProbeTableName(
                    name.schema() == null ? null : name.schema().toUpperCase(Locale.ROOT),
                    name.table().toUpperCase(Locale.ROOT));
            primaryKeys = readPrimaryKeys(meta, catalog, upper);
            columns = queryColumns(meta, catalog, upper);
        }
        for (Map<String, Object> column : columns) {
            String columnName = str(column.get("columnName"));
            column.put("primaryKey", primaryKeys == null ? null : primaryKeys.contains(columnName));
        }
        return columns;
    }

    private static List<Map<String, Object>> readTables(Connection conn, String keyword, int limit, String schema) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = safeCatalog(conn);
        String pattern = keyword == null || keyword.isBlank() ? "%" : "%" + keyword.trim() + "%";
        LinkedHashMap<String, Map<String, Object>> map = new LinkedHashMap<>();
        queryTables(meta, catalog, schema, pattern, map, limit);
        if (map.isEmpty() && keyword != null && !keyword.isBlank()) {
            queryTables(meta, catalog, schema, pattern.toUpperCase(Locale.ROOT), map, limit);
        }
        List<Map<String, Object>> list = new ArrayList<>(map.values());
        list.sort((a, b) -> String.valueOf(a.get("tableName")).compareToIgnoreCase(String.valueOf(b.get("tableName"))));
        return list;
    }

    private static void queryTables(DatabaseMetaData meta, String catalog, String schema, String pattern,
                                    LinkedHashMap<String, Map<String, Object>> map, int limit) throws SQLException {
        try (ResultSet rs = meta.getTables(catalog, schema, pattern, new String[]{"TABLE", "VIEW"})) {
            while (rs.next() && map.size() < limit) {
                String tableName = rs.getString("TABLE_NAME");
                if (tableName == null || tableName.isBlank()) continue;
                String tableSchema = rs.getString("TABLE_SCHEM");
                String key = (tableSchema == null ? "" : tableSchema) + "." + tableName;
                if (map.containsKey(key)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tableName", tableName);
                item.put("tableComment", firstNonBlank(rs.getString("REMARKS"), ""));
                item.put("schemaName", tableSchema);
                item.put("tableType", rs.getString("TABLE_TYPE"));
                map.put(key, item);
            }
        }
    }

    private static String safeCatalog(Connection conn)throws SQLException {
        return JdbcMetadataScope.catalog(conn);
    }

    private static Set<String> readPrimaryKeys(DatabaseMetaData meta, String catalog, ProbeTableName name) throws SQLException {
        Set<String> keys = new LinkedHashSet<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, name.schema(), name.table())) {
            while (rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (col != null && !col.isBlank()) keys.add(col);
            }
        } catch (java.sql.SQLFeatureNotSupportedException unsupported) {
            // Hive versions without constraint metadata still expose valid column metadata.
            return null;
        }
        return keys;
    }

    private static List<Map<String, Object>> queryColumns(DatabaseMetaData meta, String catalog, ProbeTableName name) throws SQLException {
        // Use LinkedHashMap keyed by columnName to deduplicate — some JDBC drivers
        // (Oracle, PostgreSQL, etc.) return duplicate rows when schema is null or
        // matches multiple schemas, causing the same column to appear more than once.
        LinkedHashMap<String, Map<String, Object>> map = new LinkedHashMap<>();
        String escape = meta.getSearchStringEscape();
        String tablePattern = name.table();
        if (escape != null && !escape.isEmpty()) {
            tablePattern = tablePattern.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
        }
        try (ResultSet rs = meta.getColumns(catalog, name.schema(), tablePattern, "%")) {
            while (rs.next()) {
                String columnName = rs.getString("COLUMN_NAME");
                if (columnName == null || columnName.isBlank()) continue;
                if (map.containsKey(columnName)) continue; // deduplicate: keep first occurrence
                Map<String, Object> col = new LinkedHashMap<>();
                col.put("columnName", columnName);
                col.put("columnComment", firstNonBlank(rs.getString("REMARKS"), columnName));
                col.put("dataType", jdbcTypeName(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")));
                col.put("typeName", rs.getString("TYPE_NAME"));
                col.put("columnSize", rs.getObject("COLUMN_SIZE"));
                col.put("decimalDigits", rs.getObject("DECIMAL_DIGITS"));
                col.put("nullable", rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                col.put("ordinalPosition", rs.getInt("ORDINAL_POSITION"));
                col.put("defaultValue", rs.getString("COLUMN_DEF"));
                map.put(columnName, col);
            }
        }
        List<Map<String, Object>> list = new ArrayList<>(map.values());
        list.sort((a, b) -> Integer.compare(
                ((Number) a.getOrDefault("ordinalPosition", 0)).intValue(),
                ((Number) b.getOrDefault("ordinalPosition", 0)).intValue()));
        return list;
    }

    private static String jdbcTypeName(int type, String fallback) {
        return switch (type) {
            case Types.BIGINT -> "BIGINT";
            case Types.INTEGER -> "INTEGER";
            case Types.SMALLINT -> "SMALLINT";
            case Types.TINYINT -> "TINYINT";
            case Types.DECIMAL, Types.NUMERIC -> "DECIMAL";
            case Types.DOUBLE, Types.FLOAT, Types.REAL -> "DOUBLE";
            case Types.DATE -> "DATE";
            case Types.TIME -> "TIME";
            case Types.TIMESTAMP, -101, -102 -> "TIMESTAMP";
            case Types.BOOLEAN, Types.BIT -> "BOOLEAN";
            case Types.CLOB, Types.NCLOB, Types.LONGVARCHAR, Types.LONGNVARCHAR -> "TEXT";
            case Types.BLOB, Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> "BINARY";
            default -> firstNonBlank(fallback, "VARCHAR");
        };
    }



    private static String driverClassForDbType(String dbType,String jdbcUrl) {
        String type=dbType==null?"MYSQL":dbType.trim().toUpperCase(Locale.ROOT);
        return switch(type) {
            case "MYSQL" -> "com.mysql.cj.jdbc.Driver";
            case "ORACLE", "ORACLE12+", "ORACLE12" -> "oracle.jdbc.OracleDriver";
            case "DM", "DAMENG" -> "dm.jdbc.driver.DmDriver";
            case "GBASE8A" -> "com.gbase.jdbc.Driver";
            case "GBASE8S" -> "com.gbasedbt.jdbc.Driver";
            default -> throw new IllegalArgumentException("不支持的 JDBC 数据库类型: "+dbType);
        };
    }

    private static String req(Map<String, Object> c, String key) {
        Object v = c.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            throw new IllegalArgumentException("缺少必填字段: " + key);
        }
        return String.valueOf(v);
    }

    private static class ResolvedJdbc {
        String url;
        String driverClass;
        String driverPath;
        String username;
        String password;
    }

    private record ProbeTableName(String schema, String table) {
    }
}
