package io.github.devoracode.feignauth.oauth2.store;

/** 能在共享存储中原子驱逐令牌并设置冷却的存储实现。 */
public interface SharedEvictionTokenStore extends TokenStore {

    enum EvictionResult {
        EVICTED,
        SUPPRESSED,
        NOT_REMOVED
    }

    /**
     * 在冷却期外按值驱逐令牌，实际移除条目才开始冷却。
     * @param key 缓存逻辑键
     * @param expectedAccessToken 本次请求实际使用的令牌，{@code null} 表示显式无条件驱逐
     * @param cooldownMillis 冷却时间，必须大于零
     * @return 共享存储中的驱逐结果
     */
    EvictionResult evict(String key, String expectedAccessToken, long cooldownMillis);
}
