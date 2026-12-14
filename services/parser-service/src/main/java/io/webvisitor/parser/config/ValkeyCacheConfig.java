package io.webvisitor.parser.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * Configures the Read-Only {@code cacheValkey} client for {@code parser-service}.
 */
@Configuration
public class ValkeyCacheConfig {

    @Bean(name = "cacheValkeyConnectionFactory")
    public LettuceConnectionFactory cacheValkeyConnectionFactory(
            @Value("${valkey.cache.host:localhost}") String host,
            @Value("${valkey.cache.port:6379}") int port
    ) {
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
    }

    @Bean(name = "cacheValkeyTemplate")
    public RedisTemplate<String, byte[]> cacheValkeyTemplate(
            @Qualifier("cacheValkeyConnectionFactory") RedisConnectionFactory connectionFactory
    ) {
        RedisTemplate<String, byte[]> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        template.setKeySerializer(StringRedisSerializer.UTF_8);
        template.setValueSerializer(RedisSerializer.byteArray());
        template.afterPropertiesSet();
        return template;
    }
}
