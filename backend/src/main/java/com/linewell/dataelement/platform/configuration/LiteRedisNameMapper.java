package com.linewell.dataelement.platform.configuration;
import org.redisson.api.NameMapper;
/** Redisson locks use the same dedicated Lite key namespace as RedisTemplate. */
public final class LiteRedisNameMapper implements NameMapper {
    @Override public String map(String name){return name==null||name.startsWith(LiteRedisKeySerializer.PREFIX)?name:LiteRedisKeySerializer.PREFIX+name;}
    @Override public String unmap(String name){if(name==null)return null;if(!name.startsWith(LiteRedisKeySerializer.PREFIX))throw new IllegalArgumentException("锁键不属于Lite命名空间");return name.substring(LiteRedisKeySerializer.PREFIX.length());}
}
