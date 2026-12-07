package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;

/** 令牌缓存的存储契约，允许应用替换进程内或 Redis 实现。 */
public interface TokenStore {

    /**
     * 读取指定键的缓存令牌。
     * <p>例：{@code OAuth2AccessToken token = store.get("orders:default")}。
     * @param key 缓存逻辑键，不带实现内部的前缀
     * @return 缓存令牌，缺失或已过期时返回 {@code null}
     */
    OAuth2AccessToken get(String key);

    /**
     * 写入或替换缓存令牌，过期时间由存储实现处理。
     * <p>例：{@code store.put("orders:default", refreshedToken)}。
     * @param key 缓存逻辑键
     * @param token 待缓存的非空令牌
     */
    void put(String key, OAuth2AccessToken token);

    /** 写入该租约取得的令牌。支持租约校验的存储在租约失效时返回 false。 */
    default boolean putIfOwner(String key, OAuth2AccessToken token, String lockKey, String owner) {
        put(key, token);
        return true;
    }

    /**
     * 移除指定键的缓存令牌，不比较具体的令牌值。
     * <p>例：{@code boolean removed = store.remove("orders:default")}。
     * @param key 缓存逻辑键
     * @return 实际移除缓存条目时返回 {@code true}
     */
    boolean remove(String key);

    /**
     * 仅当键中仍是期望的令牌时才移除，避免迟到的驱逐误删并发写入的新令牌。
     * <p>默认退化为 {@link #remove(String)}（不比较）：只实现旧方法的自建 store 行为不变。
     * <p>例：{@code boolean removed = store.remove("orders:default", usedAccessToken)}。
     * @param key 缓存逻辑键
     * @param expectedAccessToken 调用方实际使用过的令牌；{@code null} 表示无从比较，按无条件删除处理
     * @return 实际移除了期望的令牌时返回 {@code true}
     */
    default boolean remove(String key, String expectedAccessToken) {
        return remove(key);
    }
}
