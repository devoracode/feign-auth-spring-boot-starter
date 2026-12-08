package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 使用普通 Redis 命令取锁和解锁，解锁时的持有者检查与删除分步执行。 */
public class RedisCommandLockProvider extends RedisLockProvider {

    public RedisCommandLockProvider(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis) {
        super(redisTemplate, redis);
    }

    @Override
    protected void unlock(String lockKey, String requestId) {
        if (requestId.equals(redisTemplate.opsForValue().get(lockKey))) {
            redisTemplate.delete(lockKey);
        }
    }
}
