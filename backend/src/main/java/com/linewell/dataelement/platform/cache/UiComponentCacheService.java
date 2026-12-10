package com.linewell.dataelement.platform.cache;

import com.linewell.dataelement.platform.configuration.SystemConfigProperties;
import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Read-through cache for the active low-code component bundle.
 */
@Service
@MagicModule("uiComponentCache")
public class UiComponentCacheService {

    private static final Logger log = LoggerFactory.getLogger(UiComponentCacheService.class);
    private static final TypeReference<List<LinkedHashMap<String, Object>>> LIST_TYPE =
            new TypeReference<>() { };

    private final RegisteredMagicFunctionInvoker functions;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SystemConfigProperties properties;
    private final Object loadLock = new Object();
    private record CacheSnapshot(String version, List<Map<String, Object>> components) { }
    private volatile CacheSnapshot localCache;

    @Value("${data-element.reconciliation.role:CONTROL}")
    private String runtimeRole = "CONTROL";

    public UiComponentCacheService(
            RegisteredMagicFunctionInvoker functions,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            SystemConfigProperties properties
    ) {
        this.functions = functions;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public List<Map<String, Object>> list() {
        String expectedVersion = cacheVersion();
        CacheSnapshot local = localCache;
        if (local != null && Objects.equals(local.version(), expectedVersion)) {
            return local.components();
        }
        CacheSnapshot cached = readCache(expectedVersion);
        if (cached != null) {
            localCache = cached;
            return cached.components();
        }
        synchronized (loadLock) {
            expectedVersion = cacheVersion();
            local = localCache;
            if (local != null && Objects.equals(local.version(), expectedVersion)) {
                return local.components();
            }
            cached = readCache(expectedVersion);
            if (cached != null) {
                localCache = cached;
                return cached.components();
            }
            List<Map<String, Object>> rows = functions.invokeOrThrow("ui_compiled_components_v1", Map.of());
            // Copy only the completed callback value; failed loads never reach either cache layer.
            CacheSnapshot loaded = snapshot(expectedVersion, rows);
            writeCache(expectedVersion, loaded.components());
            localCache = loaded;
            return loaded.components();
        }
    }

    public boolean evict() {
        invalidate();
        return true;
    }

    /**
     * Invalidates the shared component package and changes its Redis version.
     * Every application instance compares that tiny version value before serving
     * its in-memory copy, so a direct control-database publish does not require
     * a process restart.
     */
    public Map<String, Object> refresh() {
        String version = invalidate();
        List<Map<String, Object>> components = list();
        return Map.of("version", version, "count", components.size());
    }

    private String invalidate() {
        synchronized (loadLock) {
            localCache = null;
            String version = nextCacheVersion();
            deleteBundle();
            return version;
        }
    }

    private void deleteBundle() {
        if (!sharedCacheEnabled()) {
            return;
        }
        try {
            redisTemplate.delete(properties.getUiComponentRedisKey());
        } catch (Exception exception) {
            log.warn("Delete UI component cache failed: {}", exception.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        if (!sharedCacheEnabled()) {
            return;
        }
        try {
            long startedAt = System.currentTimeMillis();
            // Deployment tooling may publish a component directly to the
            // control database. On a restart, do not resurrect a stale Redis
            // bundle: use the same versioned invalidation path as the explicit
            // “refresh component cache” operation before warming this instance.
            int count = ((Number) refresh().get("count")).intValue();
            log.info("UI component cache warmed: count={}, elapsedMs={}",
                    count, System.currentTimeMillis() - startedAt);
        } catch (Exception exception) {
            log.warn("Warm UI component cache failed; first request will retry: {}",
                    exception.getMessage());
        }
    }

    private CacheSnapshot readCache(String expectedVersion) {
        if (!sharedCacheEnabled()) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get(properties.getUiComponentRedisKey());
            if (json == null) {
                return null;
            }
            JsonNode root = objectMapper.readTree(json);
            if (!root.isObject()
                    || !expectedVersion.equals(root.path("version").asText())
                    || !root.path("components").isArray()) {
                return null;
            }
            List<LinkedHashMap<String, Object>> parsed = objectMapper.convertValue(
                    root.path("components"), LIST_TYPE);
            return snapshot(expectedVersion, parsed);
        } catch (Exception exception) {
            log.warn("Read UI component cache failed, fallback to database: {}",
                    exception.getMessage());
            return null;
        }
    }

    // Both cache layers publish one immutable version/bundle pair. Callers cannot
    // modify shared rows, and a concurrent refresh cannot relabel an older bundle.
    private CacheSnapshot snapshot(String version, List<? extends Map<String, Object>> rows) {
        List<Map<String, Object>> components = Collections.unmodifiableList(rows.stream()
                .map(row -> Collections.unmodifiableMap(new LinkedHashMap<>(row))).toList());
        return new CacheSnapshot(version, components);
    }

    private void writeCache(String version, List<Map<String, Object>> values) {
        // The same role guard covers reads, versions, invalidation and bundle writes.
        if (!sharedCacheEnabled()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    properties.getUiComponentRedisKey(),
                    objectMapper.writeValueAsString(Map.of(
                            "version", version,
                            "components", values
                    )),
                    positive(properties.getUiComponentCacheTtl())
            );
        } catch (Exception exception) {
            log.warn("Write UI component cache failed, continue without cache: {}",
                    exception.getMessage());
        }
    }

    private String cacheVersion() {
        if (!sharedCacheEnabled()) {
            return "local";
        }
        try {
            String key = properties.getUiComponentVersionRedisKey();
            String version = redisTemplate.opsForValue().get(key);
            if (version != null && !version.isBlank()) {
                return version;
            }
            redisTemplate.opsForValue().setIfAbsent(key, "1");
            return Objects.requireNonNullElse(redisTemplate.opsForValue().get(key), "1");
        } catch (Exception exception) {
            log.warn("Read UI component cache version failed, keep local version: {}", exception.getMessage());
            CacheSnapshot local = localCache;
            return local == null ? "local" : local.version();
        }
    }

    private String nextCacheVersion() {
        if (!sharedCacheEnabled()) {
            return "local";
        }
        try {
            // Other publishers already use opaque version stamps. Equality is the
            // invalidation contract; numeric INCR fails on their existing values.
            String version = java.util.UUID.randomUUID().toString().replace("-", "");
            redisTemplate.opsForValue().set(properties.getUiComponentVersionRedisKey(), version);
            return version;
        } catch (Exception exception) {
            log.warn("Advance UI component cache version failed: {}", exception.getMessage());
            return cacheVersion();
        }
    }

    private Duration positive(Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            return Duration.ofMinutes(15);
        }
        return value;
    }

    private boolean sharedCacheEnabled() {
        // A missing or non-worker role is the control/API process. This keeps the
        // shared cache available in deployments that do not set the optional role.
        return properties.isUiComponentCacheEnabled()
                && !"WORKER".equalsIgnoreCase(Objects.toString(runtimeRole, "").trim());
    }

}
