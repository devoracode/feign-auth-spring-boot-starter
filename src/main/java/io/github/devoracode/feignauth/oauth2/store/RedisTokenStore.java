package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.support.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;

import java.util.concurrent.TimeUnit;

/**
 * 基于 Redis 的令牌缓存。
 *
 * <p>自带 {@link StringRedisTemplate}（String 键值），令牌经 {@link JsonUtils} 写成
 * 固定类型的 JSON 文本，只依赖容器中的 {@link RedisConnectionFactory}，不要求使用方提供
 * 特定泛型/序列化器的 RedisTemplate Bean，避免泛型不兼容导致的启动失败与外部序列化器破坏读写。
 */
@Slf4j
public class RedisTokenStore implements TokenStore {

    private static final String TOKEN_SUFFIX = "token:";

    private final StringRedisTemplate redisTemplate;

    private final String keyPrefix;

    public RedisTokenStore(RedisConnectionFactory connectionFactory, FeignAuthProperties.Redis redis) {
        this(new StringRedisTemplate(connectionFactory), redis);
    }

    public RedisTokenStore(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = redis.getKeyPrefix();
    }

    /** 包内可见，供单元测试校验模板装配。 */
    StringRedisTemplate getRedisTemplate() {
        return this.redisTemplate;
    }

    /**
     * {@inheritDoc}
     * <p>Redis 按键 TTL 清理过期数据；读取到已过期条目时删除并返回 null，
     * 读取到无法反序列化的条目时尝试将其删除。
     */
    @Override
    public OAuth2AccessToken get(String key) {
        String fullKey = keyPrefix + TOKEN_SUFFIX + key;
        try {
            String value = redisTemplate.opsForValue().get(fullKey);
            if (value == null || value.isEmpty()) {
                return null;
            }
            OAuth2AccessToken token = JsonUtils.fromJson(value, OAuth2AccessToken.class);
            if (token != null && token.isExpired()) {
                redisTemplate.delete(fullKey);
                return null;
            }
            return token;
        }
        catch (SerializationException | IllegalArgumentException ex) {
            // 坏值（非法 JSON/旧格式/其他业务的 JSON）会让每次请求都静默重新拉取令牌，
            // 删除后由 put 以正确格式覆盖
            log.warn("FeignAuth [redis-store] cannot deserialize key '{}': {}, removing it",
                    fullKey, ex.getMessage());
            redisTemplate.delete(fullKey);
            return null;
        }
    }

    /**
     * {@inheritDoc}
     * <p>写入令牌 JSON 并同步设置 Redis 键 TTL；不合法的非正 TTL 按 1 秒处理。
     */
    @Override
    public void put(String key, OAuth2AccessToken token) {
        // SETEX 拒绝 ttl <= 0，因此回退到最短的合法过期时间
        long ttl = Math.max(1L, token.getTtl());
        redisTemplate.opsForValue().set(keyPrefix + TOKEN_SUFFIX + key, JsonUtils.toJson(token), ttl, TimeUnit.SECONDS);
    }

    /** {@inheritDoc} */
    @Override
    public boolean remove(String key) {
        // 与 RedisLockProvider 一致的兜底：模板由使用方注入，Boolean 结果可能为 null，拆箱前挡掉
        return Boolean.TRUE.equals(redisTemplate.delete(keyPrefix + TOKEN_SUFFIX + key));
    }
}
