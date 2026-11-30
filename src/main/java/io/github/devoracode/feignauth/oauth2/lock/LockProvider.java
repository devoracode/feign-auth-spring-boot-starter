package io.github.devoracode.feignauth.oauth2.lock;

import java.util.concurrent.Callable;

/** 按缓存键协调并发令牌刷新。 */
public interface LockProvider {

    /**
     * 获取指定键的锁后执行回调。锁是否跨实例共享以及租期，取决于具体实现。
     * <p>例：{@code String token = lockProvider.execute("orders:default", () -> fetchAccessToken())}。
     * @param <T> 回调的返回值类型
     * @param key 锁对应的逻辑键
     * @param callable 取得锁之后执行的操作
     * @return 回调的返回值
     */
    <T> T execute(String key, Callable<T> callable);
}
