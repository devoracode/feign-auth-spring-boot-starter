package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.concurrent.TimeUnit;

/**
 * 基于 Redis 的令牌缓存。
 *
 * <p>自带序列化的内部 {@link RedisTemplate}（String 键 + 固定类型 JSON 值），
 * 只依赖容器中的 {@link RedisConnectionFactory}，不要求使用方提供特定泛型/序列化器的
 * RedisTemplate Bean，避免泛型不兼容导致的启动失败与外部序列化器破坏读写。
 */
@Slf4j
public class RedisTokenStore implements TokenStore {

    private static final String TOKEN_SUFFIX = "token:";

    private final RedisTemplate<String, Object> redisTemplate;

    private final String keyPrefix;

    public RedisTokenStore(RedisConnectionFactory connectionFactory, FeignAuthProperties.Redis redis) {
        this(buildTemplate(connectionFactory), redis);
    }

    public RedisTokenStore(RedisTemplate<String, Object> redisTemplate, FeignAuthProperties.Redis redis) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = redis.getKeyPrefix();
    }

    /** 创建使用字符串键、固定类型令牌 JSON 的独立模板。 */
    private static RedisTemplate<String, Object> buildTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        StringRedisSerializer keySerializer = new StringRedisSerializer();
        OAuth2AccessTokenRedisSerializer valueSerializer = new OAuth2AccessTokenRedisSerializer();
        template.setKeySerializer(keySerializer);
        template.setHashKeySerializer(keySerializer);
        template.setValueSerializer(valueSerializer);
        template.setHashValueSerializer(valueSerializer);
        template.afterPropertiesSet();
        return template;
    }

    // 包内可见，供单元测试校验序列化器装配
    RedisTemplate<String, Object> getRedisTemplate() {
        return this.redisTemplate;
    }

    /**
     * {@inheritDoc}
     * <p>Redis 按键 TTL 清理过期数据；读取到无法反序列化或类型不匹配的条目时尝试将其删除。
     */
    @Override
    public OAuth2AccessToken get(String key) {
        String fullKey = keyPrefix + TOKEN_SUFFIX + key;
        Object value;
        try {
            value = redisTemplate.opsForValue().get(fullKey);
        }
        catch (SerializationException ex) {
            // 坏值（非法 JSON/旧格式）会让每次请求都静默重新拉取令牌，删除后由 put 以正确类型覆盖
            log.warn("FeignAuth [redis-store] cannot deserialize key '{}': {}, removing it",
                    fullKey, ex.getMessage());
            redisTemplate.delete(fullKey);
            return null;
        }
        if (value == null) {
            return null;
        }
        if (value instanceof OAuth2AccessToken) {
            return (OAuth2AccessToken) value;
        }
        // 外部写入的异常值（例如序列化器不匹配）会导致每次请求都静默重新拉取
        // 令牌；此处删除一次，使下一次 put 以正确类型覆盖。
        log.warn("FeignAuth [redis-store] unexpected value type {} for key '{}', removing it",
                value.getClass().getName(), fullKey);
        redisTemplate.delete(fullKey);
        return null;
    }

    /**
     * {@inheritDoc}
     * <p>写入令牌并同步设置 Redis 键 TTL；不合法的非正 TTL 按 1 秒处理。
     */
    @Override
    public void put(String key, OAuth2AccessToken token) {
        // SETEX 拒绝 ttl <= 0，因此回退到最短的合法过期时间
        long ttl = Math.max(1L, token.getTtl());
        redisTemplate.opsForValue().set(keyPrefix + TOKEN_SUFFIX + key, token, ttl, TimeUnit.SECONDS);
    }

    /** {@inheritDoc} */
    @Override
    public boolean remove(String key) {
        // 与 RedisLockProvider 一致的兜底：模板由使用方注入，Boolean 结果可能为 null，拆箱前挡掉
        return Boolean.TRUE.equals(redisTemplate.delete(keyPrefix + TOKEN_SUFFIX + key));
    }
}
