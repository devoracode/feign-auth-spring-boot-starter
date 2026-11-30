package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/** 使用 Redis 租约在共享同一键空间的应用实例之间协调取号。 */
@Slf4j
public class RedisLockProvider implements LockProvider {

    private static final String LOCK_SUFFIX = "lock:";
    private static final long DEFAULT_RETRY_INTERVAL_MS = 200;

    private static final String UNLOCK_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    private final StringRedisTemplate redisTemplate;
    private final String keyPrefix;
    private final int maxRetries;
    private final long lockTtlSeconds;
    private final DefaultRedisScript<Long> unlockScript;

    public RedisLockProvider(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = redis.getKeyPrefix();
        this.maxRetries = redis.getLockMaxRetries();
        this.lockTtlSeconds = redis.getLockTtlSeconds();
        this.unlockScript = new DefaultRedisScript<>(UNLOCK_SCRIPT, Long.class);
    }

    /**
     * {@inheritDoc}
     * <p>首次获取失败后按配置次数重试，间隔固定为 200 毫秒；锁到期不会中止还在执行的回调。
     * @throws FeignAuthTokenException 获取锁失败、等待中断，或回调抛出未分类的异常
     */
    @Override
    public <T> T execute(String key, Callable<T> callable) {
        String lockKey = keyPrefix + LOCK_SUFFIX + key;
        String requestId = UUID.randomUUID().toString();
        boolean locked = false;
        int retryCount = 0;

        try {
            while (!tryLock(lockKey, requestId)) {
                if (retryCount++ >= maxRetries) {
                    throw new FeignAuthTokenException("Failed to acquire lock for key: " + key);
                }
                Thread.sleep(DEFAULT_RETRY_INTERVAL_MS);
            }
            locked = true;
            return callable.call();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeignAuthTokenException("Lock acquisition interrupted for key: " + key, e);
        } catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
            throw ex;
        } catch (Exception e) {
            throw new FeignAuthTokenException("Error executing with lock for key: " + key, e);
        } finally {
            if (locked) {
                try {
                    unlock(lockKey, requestId);
                } catch (Exception ex) {
                    // 绝不掩盖原本的执行结果；锁本身会随 TTL 自动过期。
                    log.warn("FeignAuth [redis-lock] unlock failed for key: {}, lock will expire after {}s",
                            key, lockTtlSeconds, ex);
                }
            }
        }
    }

    /** 只在锁键不存在时原子设置持有者和租期。 */
    private boolean tryLock(String lockKey, String requestId) {
        Boolean success = redisTemplate.opsForValue().setIfAbsent(lockKey, requestId, lockTtlSeconds, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(success);
    }

    /** 原子比对持有者后删除锁，避免旧持有者释放后来者的锁。 */
    private void unlock(String lockKey, String requestId) {
        redisTemplate.execute(unlockScript, Collections.singletonList(lockKey), requestId);
    }
}
