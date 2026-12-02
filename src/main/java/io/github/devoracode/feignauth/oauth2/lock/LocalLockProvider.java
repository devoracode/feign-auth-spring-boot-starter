package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;

import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** 使用固定数量的分段锁协调同一进程内的并发刷新。 */
public class LocalLockProvider implements LockProvider {

    // 固定的分段数避免了无上限的按 key 锁对象，以及可能在他方仍持有锁时
    // 将其淘汰的、存在竞态的 inUse/时间戳清理逻辑。
    private static final int STRIPE_COUNT = 64;

    // 本地锁只用于进程内协调，等待上限固定为 10 秒，不暴露为配置项。
    private static final long LOCK_WAIT_TIMEOUT_MILLIS = 10_000L;

    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_COUNT];

    private final long lockWaitTimeoutMillis;

    public LocalLockProvider() {
        this(LOCK_WAIT_TIMEOUT_MILLIS);
    }

    LocalLockProvider(long lockWaitTimeoutMillis) {
        if (lockWaitTimeoutMillis <= 0L) {
            throw new IllegalArgumentException("lockWaitTimeout must be positive");
        }
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ReentrantLock();
        }
        this.lockWaitTimeoutMillis = lockWaitTimeoutMillis;
    }

    /**
     * {@inheritDoc}
     * <p>不同键可能落在同一分段；等待上限固定为 10 秒，超时后不再阻塞业务线程。
     * @throws FeignAuthTokenException 等待超时、等待中断，或回调抛出未分类的异常
     */
    @Override
    public <T> T execute(String key, Callable<T> callable) {
        ReentrantLock lock = this.stripes[stripeIndex(key)];
        try {
            if (!lock.tryLock(lockWaitTimeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new FeignAuthTokenException("Failed to acquire lock for key: " + key);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeignAuthTokenException("Lock acquisition interrupted for key: " + key, e);
        }
        try {
            return callable.call();
        } catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
            throw ex;
        } catch (Exception e) {
            throw new FeignAuthTokenException("Error executing with lock for key: " + key, e);
        } finally {
            lock.unlock();
        }
    }

    /** 将键映射到固定分段，用位掩码规避 {@code Math.abs(Integer.MIN_VALUE)} 仍为负数的问题。 */
    private static int stripeIndex(String key) {
        int hash = key == null ? 0 : key.hashCode();
        return (hash & 0x7fffffff) % STRIPE_COUNT;
    }

}
