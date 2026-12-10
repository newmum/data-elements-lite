package com.linewell.dataelement.platform.configuration;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/** Retains the original Magic Redis utility's value/hash codecs on the single configured connection. */
@Configuration
public class LiteRedisConfiguration {
    @Bean public RedisTemplate<String,Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String,Object> template=new RedisTemplate<>();template.setConnectionFactory(connectionFactory);
        ObjectMapper mapper=new ObjectMapper();mapper.setVisibility(PropertyAccessor.ALL,JsonAutoDetect.Visibility.ANY);
        Jackson2JsonRedisSerializer<Object> values=new Jackson2JsonRedisSerializer<>(mapper,Object.class);
        template.setKeySerializer(new LiteRedisKeySerializer());template.setValueSerializer(values);
        template.setHashKeySerializer(new StringRedisSerializer());template.setHashValueSerializer(values);
        template.afterPropertiesSet();return template;
    }
}
