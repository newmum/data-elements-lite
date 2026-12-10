package com.linewell.dataelement.integration.flowserve;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.magicapi.datasource.model.MagicDynamicDataSource;
import org.ssssssss.script.annotation.Comment;

/**
 * Resolves FlowServe runtime connections from the platform datasource registry.
 *
 * <p>{@code db_datasource_t} is the only datasource master table. FlowServe keeps no
 * separate datasource CRUD model; it only adapts registered platform connections to
 * Magic API runtime modules.</p>
 */
@Component
@MagicModule("flowDataSource")
public class FlowServeDataSourceRuntime {
    private static final Logger log = LoggerFactory.getLogger(FlowServeDataSourceRuntime.class);
    private final ObjectMapper mapper;
    private final RegisteredMagicFunctionInvoker connectionProperties;
    private final MagicDynamicDataSource dynamicDataSource;
    private final boolean preloadDataSources;
    private final Map<String, String> registeredFingerprints = new ConcurrentHashMap<>();

    public FlowServeDataSourceRuntime(
            ObjectMapper mapper,
            RegisteredMagicFunctionInvoker connectionProperties,
            MagicDynamicDataSource dynamicDataSource,
            @Value("${flowserve.runtime.preload-data-sources:false}") boolean preloadDataSources) {
        this.mapper = mapper;
        this.connectionProperties = connectionProperties;
        this.dynamicDataSource = dynamicDataSource;
        this.preloadDataSources = preloadDataSources;
    }

    /** Returns the normalized connection configuration for a datasource ID or unique name. */
    @Comment("读取主平台已登记数据源的真实运行配置")
    public Map<String, Object> configByName(String reference) {
        return resolve(reference).config();
    }

    /**
     * Ensures a JDBC datasource is registered and returns its canonical Magic key.
     * New compiled flows use datasource IDs, so duplicate display names cannot collide.
     */
    @Comment("确保主平台 JDBC 数据源已注册到 Magic 运行时")
    public String ensureRuntime(String reference) {
        ResolvedDataSource source = resolve(reference);
        if (!isJdbc(source)) {
            throw new IllegalArgumentException(
                    "数据源不是 JDBC 类型：" + source.name() + "（" + source.type() + "）");
        }
        registerKey(source, source.id());
        return runtimeName(source.id());
    }

    @Comment("获取当前工作区的 Magic 运行时数据源名称")
    public String runtimeName(String reference) {
        return reference;
    }

    /** Registers current platform JDBC sources at startup for existing published scripts. */
    @EventListener(ApplicationReadyEvent.class)
    @SuppressWarnings("unchecked")
    public void registerAll() {
        if (!preloadDataSources) {
            log.info("FlowServe datasource preloading is disabled; runtime connections will be registered on demand");
            return;
        }
        List<Map<String, Object>> rows = connectionProperties.invokeOrThrow("datasource_connection_v1",
                cn.hutool.core.lang.Dict.of("operation", "flowRuntimePreload", "input",
                        cn.hutool.core.lang.Dict.create(), "javaBoundary", true));

        for (Map<String, Object> row : rows) {
            ResolvedDataSource source = fromRow((Map<String, Object>) row.get("row"));
            if (!isJdbc(source)) {
                continue;
            }
                try {
                    registerKey(source, source.id());
                    if (Boolean.TRUE.equals(row.get("legacyAlias"))) {
                        // Compatibility alias for scripts published before datasource IDs became canonical.
                        registerKey(source, source.name());
                    }
                } catch (Exception ignored) {
                    // One unavailable external driver or source must not block platform startup.
                }
        }
    }

    private ResolvedDataSource resolve(String reference) {
        Map<String, Object> resolved = connectionProperties.invokeOrThrow("datasource_connection_v1",
                cn.hutool.core.lang.Dict.of("operation", "flowRuntimeResolve", "input", cn.hutool.core.lang.Dict.of(
                        "reference", reference), "javaBoundary", true));
        return resolved(resolved);
    }

    private ResolvedDataSource fromRow(Map<String, Object> row) {
        Map<String, Object> resolved = connectionProperties.invokeOrThrow("datasource_connection_v1",
                cn.hutool.core.lang.Dict.of("operation", "flowRuntimeRow", "input", cn.hutool.core.lang.Dict.of(
                        "row", row), "javaBoundary", true));
        return resolved(resolved);
    }

    @SuppressWarnings("unchecked")
    private ResolvedDataSource resolved(Map<String, Object> source) {
        return new ResolvedDataSource((String) source.get("id"), (String) source.get("name"),
                (String) source.get("type"), (Map<String, Object>) source.get("config"));
    }

    private void registerKey(ResolvedDataSource source, String key) {
        String url = text(source.config().get("url"));
        String inferredDriver = inferDriver(url);
        String driver = text(source.config().get("driverClassName"));
        if (driver.isBlank()) {
            driver = inferredDriver;
        }
        String runtimeKey = runtimeName(key);
        String fingerprint = write(source.config()) + "|" + driver;
        if (fingerprint.equals(registeredFingerprints.get(runtimeKey))) {
            return;
        }

        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName(driver);
        dataSource.setUrl(url);
        dataSource.setUsername(text(source.config().get("username")));
        dataSource.setPassword(text(source.config().get("password")));
        dynamicDataSource.put(runtimeKey, dataSource);
        registeredFingerprints.put(runtimeKey, fingerprint);
    }

    private boolean isJdbc(ResolvedDataSource source) {
        return text(source.config().get("url")).toLowerCase(Locale.ROOT).startsWith("jdbc:");
    }

    private String write(Map<String, Object> value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalArgumentException("数据源配置序列化失败", exception);
        }
    }

    private String inferDriver(String url) {
        String value = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (value.startsWith("jdbc:mysql:")) return "com.mysql.cj.jdbc.Driver";
        if (value.startsWith("jdbc:oracle:")) return "oracle.jdbc.OracleDriver";
        if (value.startsWith("jdbc:dm:")) return "dm.jdbc.driver.DmDriver";
        if (value.startsWith("jdbc:gbase:")) return "com.gbase.jdbc.Driver";
        if (value.startsWith("jdbc:gbasedbt-sqli:")) return "com.gbasedbt.jdbc.Driver";
        throw new IllegalArgumentException("Lite仅支持MySQL、Oracle、达梦和GBase登记连接");
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private record ResolvedDataSource(
            String id, String name, String type, Map<String, Object> config) {}
}
