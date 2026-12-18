package io.webvisitor.fetcher.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

/**
 * Configures separate logical Valkey clients ({@code cacheValkey} and {@code stateValkey})
 * so cache and state can be split onto separate physical instances without code changes.
 */
@Configuration
public class ValkeyConfig {

    @Bean(name = "cacheValkeyConnectionFactory")
    public LettuceConnectionFactory cacheValkeyConnectionFactory(
            @Value("${valkey.cache.host:localhost}") String host,
            @Value("${valkey.cache.port:6379}") int port,
            @Value("${valkey.command-timeout-ms:3000}") long commandTimeoutMs
    ) {
        return createConnectionFactory(host, port, commandTimeoutMs);
    }

    @Bean(name = "stateValkeyConnectionFactory")
    public LettuceConnectionFactory stateValkeyConnectionFactory(
            @Value("${valkey.state.host:localhost}") String host,
            @Value("${valkey.state.port:6379}") int port,
            @Value("${valkey.command-timeout-ms:3000}") long commandTimeoutMs
    ) {
        return createConnectionFactory(host, port, commandTimeoutMs);
    }

    private static LettuceConnectionFactory createConnectionFactory(String host, int port, long commandTimeoutMs) {
        if (commandTimeoutMs <= 0) {
            throw new IllegalArgumentException("valkey.command-timeout-ms must be > 0, got: " + commandTimeoutMs);
        }
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(commandTimeoutMs))
                .build();
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port), clientConfig);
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

    @Bean(name = "stateValkeyTemplate")
    public StringRedisTemplate stateValkeyTemplate(
            @Qualifier("stateValkeyConnectionFactory") RedisConnectionFactory connectionFactory
    ) {
        return new StringRedisTemplate(connectionFactory);
    }
}
