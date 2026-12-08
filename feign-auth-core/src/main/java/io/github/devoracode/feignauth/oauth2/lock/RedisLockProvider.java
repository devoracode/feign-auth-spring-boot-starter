package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.support.RedisKeySlots;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 使用 Redis 租约在共享同一键空间的应用实例之间协调取号。 */
@Slf4j
public class RedisLockProvider implements LockProvider {

    private static final String LOCK_SUFFIX = "lock:";

    private static final long INITIAL_RETRY_INTERVAL_MS = 50L;

    // 退避「基准值」的上限：基准翻倍到 400ms 后不再增长，抖动叠加在基准之上
    private static final long MAX_RETRY_BASE_MILLIS = 400L;

    private static final String UNLOCK_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    protected final StringRedisTemplate redisTemplate;
    private final String keyPrefix;
    private final int maxRetries;
    private final long lockTtlSeconds;
    private final long lockWaitTimeoutMillis;
    private final DefaultRedisScript<Long> unlockScript;
    private final LongSupplier nanoClock;
    private volatile Boolean clustered;

    /** 使用 Redis 连接和 Redis 锁配置创建分布式锁提供者。 */
    public RedisLockProvider(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis) {
        this(redisTemplate, redis, System::nanoTime);
    }

    /** 测试缝：替换单调时钟，确定性验证 Redis 命令跨过等待截止时间后的行为。 */
    RedisLockProvider(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis,
            LongSupplier nanoClock) {
        if (nanoClock == null) {
            throw new IllegalArgumentException("nanoClock must not be null");
        }
        this.redisTemplate = redisTemplate;
        this.keyPrefix = redis.getKeyPrefix();
        this.maxRetries = redis.getLockMaxRetries();
        this.lockTtlSeconds = redis.getLockTtlSeconds();
        // 配置校验已保证 >= 1ms；这里再兜底，避免调用方绕过 Spring 校验后截断成 0
        this.lockWaitTimeoutMillis = Math.max(1L, redis.getLockWaitTimeout().toMillis());
        this.unlockScript = new DefaultRedisScript<>(UNLOCK_SCRIPT, Long.class);
        this.nanoClock = nanoClock;
    }

    /**
     * {@inheritDoc}
     * <p>首次获取失败后按配置次数重试，间隔从 50 毫秒指数退避到 400 毫秒并带抖动；
     * 等待总时长受 {@code feign-auth.cache.redis.lock-wait-timeout} 限制。
     * <p>同步 Redis 驱动无法在命令进行中取消调用。若 {@code SET NX} 在截止时间后才返回，
     * 本次获取按超时处理；结果恰好拿到锁时先原子释放，再抛异常，绝不执行回调。
     * @throws FeignAuthTokenException 获取锁失败、等待中断，或回调抛出未分类的异常
     */
    @Override
    public <T> T execute(String key, Callable<T> callable) {
        return executeWithOwner(key, (lockKey, owner) -> callable.call());
    }

    @Override
    public <T> T executeWithOwner(String key, OwnedCallable<T> callable) {
        String lockKey = null;
        String requestId = UUID.randomUUID().toString();
        boolean locked = false;
        int retryCount = 0;
        long deadline = this.nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(lockWaitTimeoutMillis);
        long retryIntervalMillis = INITIAL_RETRY_INTERVAL_MS;

        try {
            // 取锁循环单独收敛：这一段的 Redis 故障意味着锁根本没拿到，
            // 不能读成「锁内执行失败」把排查方向带偏
            try {
                lockKey = resolveLockKey(key);
                while (true) {
                    // 上一轮退避可能恰好把预算耗完，此时不能再发一次可能同样缓慢的 Redis 命令
                    if (retryCount > 0 && remainingMillis(deadline) <= 0L) {
                        throw acquisitionTimeout(key);
                    }
                    boolean acquired = tryLock(lockKey, requestId);
                    if (acquired) {
                        // SETNX 本身可能阻塞到超过等待预算；锁已经产生，必须在 finally 中释放，
                        // 但不能把一枚迟到的锁用于执行回调。
                        locked = true;
                        if (remainingMillis(deadline) <= 0L) {
                            throw acquisitionTimeout(key);
                        }
                        break;
                    }
                    long remainingMillis = remainingMillis(deadline);
                    if (retryCount++ >= maxRetries || remainingMillis <= 0L) {
                        throw acquisitionTimeout(key);
                    }
                    Thread.sleep(Math.min(retryIntervalMillis, remainingMillis));
                    retryIntervalMillis = nextRetryInterval(retryIntervalMillis);
                }
            }
            catch (FeignAuthTokenException ex) {
                throw ex;
            }
            catch (RuntimeException ex) {
                throw new FeignAuthTokenException("Failed to acquire lock for key: " + key, ex);
            }
            long startedAt = this.nanoClock.getAsLong();
            try {
                return callable.call(lockKey, requestId);
            }
            catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
                throw ex;
            }
            catch (Exception ex) {
                throw new FeignAuthTokenException("Error executing with lock for key: " + key, ex);
            }
            finally {
                // 回调抛异常时同样要判定：锁可能在回调中途已到期，那正是最需要提示的场景
                warnIfLeaseExpired(key, startedAt);
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeignAuthTokenException("Lock acquisition interrupted for key: " + key, e);
        }
        finally {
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

    private String resolveLockKey(String key) {
        String lockKey = keyPrefix + LOCK_SUFFIX + key;
        String tokenKey = keyPrefix + "token:" + key;
        if (RedisKeySlots.sameSlot(lockKey, tokenKey)) {
            return lockKey;
        }
        Boolean clusterConnection = this.clustered;
        if (clusterConnection == null) {
            clusterConnection = Boolean.TRUE.equals(redisTemplate.execute(
                    (RedisCallback<Boolean>) connection -> connection instanceof RedisClusterConnection));
            this.clustered = clusterConnection;
        }
        return clusterConnection ? RedisKeySlots.colocatedKey(keyPrefix, "lock-slot:", key, tokenKey) : lockKey;
    }

    private long remainingMillis(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - this.nanoClock.getAsLong());
    }

    private static FeignAuthTokenException acquisitionTimeout(String key) {
        return new FeignAuthTokenException("Failed to acquire lock for key: " + key);
    }

    /** 只在锁键不存在时原子设置持有者和租期。 */
    private boolean tryLock(String lockKey, String requestId) {
        Boolean success = redisTemplate.opsForValue().setIfAbsent(lockKey, requestId, lockTtlSeconds, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(success);
    }

    /** 原子比对持有者后删除锁，避免旧持有者释放后来者的锁。 */
    protected void unlock(String lockKey, String requestId) {
        redisTemplate.execute(unlockScript, Collections.singletonList(lockKey), requestId);
    }

    /**
     * 指数退避并加入 ±25% 抖动，避免大量实例在同一时刻重试。
     *
     * <p>基准值封顶在 {@link #MAX_RETRY_BASE_MILLIS}（400ms），<b>抖动在封顶之后叠加</b>。
     * 先叠抖动再整体截断会把抖动整段削掉：基准一旦封顶，间隔就退化成固定的 400ms——
     * 恰好抹掉了抖动要解决的「多实例在同一时刻重试」问题。叠加后稳态间隔落在 300~500ms。
     *
     * <p>包内可见，供单元测试校验退避与抖动的取值范围。
     */
    static long nextRetryInterval(long currentMillis) {
        long base = Math.min(currentMillis * 2L, MAX_RETRY_BASE_MILLIS);
        long jitterRange = Math.max(1L, base / 4L);
        return base + ThreadLocalRandom.current().nextLong(-jitterRange, jitterRange + 1L);
    }

    /** 回调耗时超过租期时锁已可能被其他实例获得，记录 WARN 便于定位重复取号。 */
    private void warnIfLeaseExpired(String key, long startedAtNanos) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(this.nanoClock.getAsLong() - startedAtNanos);
        if (elapsedMillis > TimeUnit.SECONDS.toMillis(lockTtlSeconds) && log.isWarnEnabled()) {
            log.warn("FeignAuth [redis-lock] callable exceeded lock TTL for key: {}, elapsed={}ms, ttl={}s;"
                    + " another instance may fetch a duplicate token", key, elapsedMillis, lockTtlSeconds);
        }
    }
}
