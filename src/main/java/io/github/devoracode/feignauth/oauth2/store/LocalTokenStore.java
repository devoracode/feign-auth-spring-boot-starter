package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 进程内令牌缓存，读取时惰性清理已过期条目。 */
public class LocalTokenStore implements TokenStore {

    private final Map<String, OAuth2AccessToken> cache = new ConcurrentHashMap<>();

    /**
     * {@inheritDoc}
     * <p>读取时按令牌的绝对过期时间判断并清理过期条目。
     */
    @Override
    public OAuth2AccessToken get(String key) {
        OAuth2AccessToken token = cache.get(key);
        if (token != null && token.isExpired()) {
            // 只摘掉读到的这个条目：判断期间别的线程可能已刷新写入新令牌，无条件 remove 会误删它
            cache.remove(key, token);
            return null;
        }
        return token;
    }

    /** {@inheritDoc} */
    @Override
    public void put(String key, OAuth2AccessToken token) {
        cache.put(key, token);
    }

    /** {@inheritDoc} */
    @Override
    public boolean remove(String key) {
        return cache.remove(key) != null;
    }

    /**
     * {@inheritDoc}
     * <p>按令牌值做 CAS 删除：缓存里已是别的令牌（被并发刷新）时不动它。
     */
    @Override
    public boolean remove(String key, String expectedAccessToken) {
        if (expectedAccessToken == null) {
            return remove(key);
        }
        OAuth2AccessToken current = cache.get(key);
        return current != null && expectedAccessToken.equals(current.getAccessToken())
                && cache.remove(key, current);
    }
}
