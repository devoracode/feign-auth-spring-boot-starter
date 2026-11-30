package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;

import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantLock;

/** 使用固定数量的分段锁协调同一进程内的并发刷新。 */
public class LocalLockProvider implements LockProvider {

    // 固定的分段数避免了无上限的按 key 锁对象，以及可能在他方仍持有锁时
    // 将其淘汰的、存在竞态的 inUse/时间戳清理逻辑。
    private static final int STRIPE_COUNT = 64;

    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_COUNT];

    public LocalLockProvider() {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ReentrantLock();
        }
    }

    /**
     * {@inheritDoc}
     * <p>不同键可能落在同一分段；回调退出时释放该分段的锁。
     * @throws FeignAuthTokenException 回调抛出未分类的异常
     */
    @Override
    public <T> T execute(String key, Callable<T> callable) {
        ReentrantLock lock = this.stripes[stripeIndex(key)];
        lock.lock();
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
