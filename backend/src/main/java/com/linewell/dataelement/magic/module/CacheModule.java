package com.linewell.dataelement.magic.module;

import cn.hutool.cache.CacheUtil;
import cn.hutool.cache.impl.TimedCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.script.annotation.Comment;

/**
 * @Description: 缓存模块
 * @Author: Hjiahao
 * @Date: 2024/10/23 14:51:11
 * @Copyright: Fujian Linewell Software Co., Ltd. All rights reserved.
 */
@Component
@MagicModule("CacheModule")
@Slf4j
public class CacheModule {

	private final static TimedCache<String, String> cache = CacheUtil.newTimedCache(5000 * 1000);

	@Comment("getCache")
	public String getCache(@Comment("key")String key) {
		return cache.get(key);
	}

	@Comment("putCache")
	public void putCache(@Comment("key") String key, @Comment("value") String value) {
		cache.put(key, value);
	}

    private final java.util.Map<String, java.util.Map<String, Object>> states = new java.util.HashMap<>();

    @Comment("按命名空间串行执行进程状态回调；状态跨资源热刷新保留，重启清空")
    public synchronized Object withState(String namespace,
            java.util.function.Function<java.util.Map<String, Object>, Object> action) {
        if (namespace == null || namespace.isBlank()) throw new IllegalArgumentException("State namespace required");
        java.util.Objects.requireNonNull(action, "action");
        return action.apply(states.computeIfAbsent(namespace, ignored -> new java.util.LinkedHashMap<>()));
    }
}
