package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 使用按 key 创建的公平锁协调同一进程内的并发刷新。
 *
 * <p>每个 key 独占一把锁，不同 key 之间不存在分段冲突；锁对象随引用计数归零回收，
 * 因此映射表的大小只与同时在用的 key 数量有关。等待中的线程也计入引用，
 * 持锁线程释放后条目不会在仍有线程排队时被换掉。
 */
@Slf4j
public class LocalLockProvider implements LockProvider {

    // 本地锁只用于进程内协调，等待上限固定为 10 秒，不暴露为配置项。
    private static final long LOCK_WAIT_TIMEOUT_MILLIS = 10_000L;

    // 与等待上限同值：持有者超过 10 秒时，同一 key 的后续调用已经等不到锁而失败。
    private static final long HOLD_WARN_MILLIS = LOCK_WAIT_TIMEOUT_MILLIS;

    /** {@code null} 键的占位符：{@link ConcurrentHashMap} 不接受 null 键。 */
    private static final Object NULL_KEY = new Object();

    private final ConcurrentHashMap<Object, LockRef> locks = new ConcurrentHashMap<>();

    private final long lockWaitTimeoutMillis;

    private final long holdWarnMillis;

    public LocalLockProvider() {
        this(LOCK_WAIT_TIMEOUT_MILLIS, HOLD_WARN_MILLIS);
    }

    LocalLockProvider(long lockWaitTimeoutMillis) {
        this(lockWaitTimeoutMillis, HOLD_WARN_MILLIS);
    }

    LocalLockProvider(long lockWaitTimeoutMillis, long holdWarnMillis) {
        if (lockWaitTimeoutMillis <= 0L) {
            throw new IllegalArgumentException("lockWaitTimeout must be positive");
        }
        if (holdWarnMillis <= 0L) {
            throw new IllegalArgumentException("holdWarnMillis must be positive");
        }
        this.lockWaitTimeoutMillis = lockWaitTimeoutMillis;
        this.holdWarnMillis = holdWarnMillis;
    }

    /**
     * {@inheritDoc}
     * <p>等待上限固定为 10 秒，超时后不再阻塞业务线程；持锁超过上限记一条 WARN。
     * @throws FeignAuthTokenException 等待超时、等待中断，或回调抛出未分类的异常
     */
    @Override
    public <T> T execute(String key, Callable<T> callable) {
        Object lockKey = key == null ? NULL_KEY : key;
        LockRef ref = retain(lockKey);
        boolean locked = false;
        try {
            locked = ref.lock.tryLock(this.lockWaitTimeoutMillis, TimeUnit.MILLISECONDS);
            if (!locked) {
                throw new FeignAuthTokenException("Failed to acquire lock for key: " + key);
            }
            long startedAtNanos = System.nanoTime();
            try {
                return callable.call();
            }
            catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
                throw ex;
            }
            catch (Exception e) {
                throw new FeignAuthTokenException("Error executing with lock for key: " + key, e);
            }
            finally {
                warnIfHeldTooLong(key, startedAtNanos);
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeignAuthTokenException("Lock acquisition interrupted for key: " + key, e);
        }
        finally {
            // 必须先解锁再减计数：反过来的话条目可能在仍持锁时被移除，
            // 后来的线程会拿到一把新锁，同一 key 上出现两个执行者。
            // unlock 放在内层 try，保证它抛异常时引用计数仍会释放，条目不会永久泄漏
            try {
                if (locked) {
                    ref.lock.unlock();
                }
            }
            finally {
                release(lockKey);
            }
        }
    }

    /** 取出或创建键对应的锁并增加引用计数；计数含等待中的线程，故持锁期间条目不会被移除。 */
    private LockRef retain(Object key) {
        return this.locks.compute(key, (ignored, existing) -> {
            LockRef ref = existing == null ? new LockRef() : existing;
            ref.references++;
            return ref;
        });
    }

    /** 引用计数归零才移除条目，避免在仍有线程排队时换用一把新锁。 */
    private void release(Object key) {
        this.locks.computeIfPresent(key, (ignored, ref) -> --ref.references == 0 ? null : ref);
    }

    /** 持锁超过等待上限时记录 WARN：同一 key 的后续调用此刻已经等不到锁。 */
    private void warnIfHeldTooLong(String key, long startedAtNanos) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        if (elapsedMillis > this.holdWarnMillis && log.isWarnEnabled()) {
            log.warn("FeignAuth [local-lock] callable exceeded lock hold limit for key: {}, elapsed={}ms,"
                    + " limit={}ms; callers waiting on the same key will time out", key, elapsedMillis,
                    this.holdWarnMillis);
        }
    }

    /** 当前仍在使用的锁条目数。包内可见，供单元测试校验条目回收。 */
    int trackedKeyCount() {
        return this.locks.size();
    }

    /** 指定键当前的引用计数（持锁与等待中的线程）。包内可见，供单元测试校验条目不会被提前移除。 */
    int trackedReferences(String key) {
        LockRef ref = this.locks.get(key == null ? NULL_KEY : key);
        return ref == null ? 0 : ref.references;
    }

    /** 单个键的公平锁与引用计数；计数只在 {@link #locks} 的 compute 中读写。 */
    private static final class LockRef {

        private final ReentrantLock lock = new ReentrantLock(true);

        private int references;

    }

}
