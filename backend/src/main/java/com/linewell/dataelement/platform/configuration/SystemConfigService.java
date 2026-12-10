package com.linewell.dataelement.platform.configuration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.script.annotation.Comment;

/** Per-scope configuration cache mechanics; registered Magic owns reads and value rules. */
@Service
@MagicModule("systemConfig")
public class SystemConfigService {
    private static final Logger log = LoggerFactory.getLogger(SystemConfigService.class);
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SystemConfigProperties properties;
    private final ConcurrentMap<String,Object> loadLocks = new ConcurrentHashMap<>();

    public SystemConfigService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
            SystemConfigProperties properties) {
        this.redisTemplate=redisTemplate;
        this.objectMapper=objectMapper;
        this.properties=properties;
    }

    @Comment("读取配置缓存技术参数；不是业务数据查询")
    public SystemConfigProperties configuration() { return properties; }

    @Comment("按配置组与公开范围键串行回填缓存；加载回调由Magic提供values和ttlSeconds")
    @SuppressWarnings("unchecked")
    public Object cachedScope(String group,boolean publicOnly,
            Supplier<?> loader) {
        Objects.requireNonNull(loader,"loader");
        String key=cacheKey(group,false,publicOnly);
        Map<String,Object> cached=readCache(key);
        if(cached!=null)return cached;
        Object lock=loadLocks.computeIfAbsent(key,ignored->new Object());
        try {
            synchronized(lock) {
                cached=readCache(key);
                if(cached!=null)return cached;
                Object outcome=Objects.requireNonNull(loader.get(),"loaded");
                // Native callers rethrow this outcome only after Magic has unwound; never cache failures.
                if(outcome instanceof RuntimeException || outcome instanceof Error)return outcome;
                Map<String,Object> loaded=(Map<String,Object>)outcome;
                Map<String,Object> values=Collections.unmodifiableMap(new LinkedHashMap<>(
                        (Map<String,Object>)Objects.requireNonNull(loaded.get("values"),"values")));
                long seconds=((Number)Objects.requireNonNull(loaded.get("ttlSeconds"),"ttlSeconds")).longValue();
                writeCache(key,values,Duration.ofSeconds(seconds));
                return values;
            }
        } finally {loadLocks.remove(key,lock);}
    }

    @Comment("按原规则失效当前单库命名空间的配置缓存")
    public boolean evict(String group) {
        evictScope(normalizeGroup(group));
        return true;
    }

    private void evictScope( String group) {
        deleteCache( group, false);
        deleteCache( group, true);
        deleteCache( group, false, true);
        deleteCache( group, true, true);
    }


    private Map<String, Object> readCache(String cacheKey) {
        if (!properties.isCacheEnabled()) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get(cacheKey);
            if (json == null) {
                return null;
            }
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception exception) {
            log.warn("Read system config cache failed, key={}, fallback to database: {}",
                    cacheKey, exception.getMessage());
            return null;
        }
    }

    private void writeCache(String cacheKey, Map<String, Object> values, Duration ttl) {
        if (!properties.isCacheEnabled()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    cacheKey,
                    objectMapper.writeValueAsString(values),
                    ttl
            );
        } catch (Exception exception) {
            log.warn("Write system config cache failed, key={}, continue without cache: {}",
                    cacheKey, exception.getMessage());
        }
    }

    private void deleteCache(
            
            String group,
            boolean includeSensitive
    ) {
        deleteCache( group, includeSensitive, false);
    }

    private void deleteCache(
            
            String group,
            boolean includeSensitive,
            boolean publicOnly
    ) {
        if (!properties.isCacheEnabled()) {
            return;
        }
        String key = cacheKey( group, includeSensitive, publicOnly);
        try {
            redisTemplate.delete(key);
        } catch (Exception exception) {
            log.warn("Delete system config cache failed, key={}: {}", key, exception.getMessage());
        }
    }

    private String cacheKey(
            
            String group,
            boolean includeSensitive,
            boolean publicOnly
    ) {
        return String.join(
                ":",
                properties.getRedisKeyPrefix(),
                
                group.toLowerCase(Locale.ROOT),
                publicOnly ? "public-scope" : "all-scopes",
                includeSensitive ? "internal" : "public"
        );
    }

    private String normalizeGroup(String value) {
        String group = Objects.requireNonNullElse(value, "").trim().toUpperCase(Locale.ROOT);
        if (!group.matches("[A-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid system config group");
        }
        return group;
    }

}
