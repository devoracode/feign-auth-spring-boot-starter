package io.github.devoracode.feignauth.oauth2.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.support.JsonUtils;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;

/** 使用普通 Redis 命令共享令牌缓存。条件检查和更新分步执行。 */
public class RedisCommandTokenStore extends RedisTokenStore {

    public RedisCommandTokenStore(RedisConnectionFactory factory, FeignAuthProperties.Redis redis) {
        super(factory, redis);
    }

    @Override
    public boolean putIfOwner(String key, OAuth2AccessToken token, String lockKey, String owner) {
        StringRedisTemplate redis = getRedisTemplate();
        return owner.equals(redis.opsForValue().get(lockKey)) && Boolean.TRUE.equals(
                redis.opsForValue().setIfAbsent(tokenKey(key), JsonUtils.toJson(token),
                        Math.max(1L, token.getTtl()), TimeUnit.SECONDS));
    }

    @Override
    public boolean remove(String key, String expectedAccessToken) {
        if (expectedAccessToken == null) {
            return remove(key);
        }
        String tokenKey = tokenKey(key);
        String value = getRedisTemplate().opsForValue().get(tokenKey);
        return matches(value, expectedAccessToken) && deleteIfUnchanged(tokenKey, value);
    }

    @Override
    public EvictionResult evict(String key, String expectedAccessToken, long cooldownMillis) {
        StringRedisTemplate redis = getRedisTemplate();
        String tokenKey = tokenKey(key);
        String cooldownKey = cooldownKey(key, tokenKey);
        if (Boolean.TRUE.equals(redis.hasKey(cooldownKey))) {
            return EvictionResult.SUPPRESSED;
        }
        String value = redis.opsForValue().get(tokenKey);
        if (!matches(value, expectedAccessToken)) {
            return EvictionResult.NOT_REMOVED;
        }
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(cooldownKey, "1", cooldownMillis,
                TimeUnit.MILLISECONDS))) {
            return EvictionResult.SUPPRESSED;
        }
        return deleteIfUnchanged(tokenKey, value) ? EvictionResult.EVICTED : EvictionResult.NOT_REMOVED;
    }

    @Override
    boolean deleteIfUnchanged(String fullKey, String value) {
        StringRedisTemplate redis = getRedisTemplate();
        return value.equals(redis.opsForValue().get(fullKey)) && Boolean.TRUE.equals(redis.delete(fullKey));
    }

    private static boolean matches(String value, String expectedAccessToken) {
        if (value == null || expectedAccessToken == null) {
            return value != null;
        }
        try {
            JsonNode json = JsonUtils.readTree(value);
            return json != null && expectedAccessToken.equals(json.path("accessToken").textValue());
        }
        catch (JsonProcessingException ex) {
            return false;
        }
    }
}
