package com.linewell.dataelement.platform.configuration;

import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;

/** Connection-level key namespace; hash field names and stored values keep their original codecs. */
public final class LiteRedisKeySerializer extends StringRedisSerializer {
    public static final String PREFIX="data-elements-lite:";
    @Override public byte[] serialize(String value) {
        if(value==null)return null;
        return super.serialize(value.startsWith(PREFIX)?value:PREFIX+value);
    }
    @Override public String deserialize(byte[] value) {
        String key=super.deserialize(value);if(key==null)return null;
        if(!key.startsWith(PREFIX))throw new SerializationException("缓存键不属于Lite命名空间");
        return key.substring(PREFIX.length());
    }
}
