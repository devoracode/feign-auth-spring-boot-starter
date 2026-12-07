package io.github.devoracode.feignauth.oauth2.store;

/** 在共享存储中协调令牌驱逐与冷却的存储实现。 */
public interface SharedEvictionTokenStore extends TokenStore {

    enum EvictionResult {
        EVICTED,
        SUPPRESSED,
        NOT_REMOVED
    }

    /**
     * 在冷却期外按值尝试驱逐令牌。冷却标记与删除的原子性由实现决定。
     * @param key 缓存逻辑键
     * @param expectedAccessToken 本次请求实际使用的令牌，{@code null} 表示显式无条件驱逐
     * @param cooldownMillis 冷却时间，必须大于零
     * @return 共享存储中的驱逐结果
     */
    EvictionResult evict(String key, String expectedAccessToken, long cooldownMillis);
}
