package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.support.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.ClusterSlotHashUtil;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.SerializationException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * 基于 Redis 的令牌缓存。
 *
 * <p>自带 {@link StringRedisTemplate}（String 键值），令牌经 {@link JsonUtils} 写成
 * 固定类型的 JSON 文本，只依赖容器中的 {@link RedisConnectionFactory}，不要求使用方提供
 * 特定泛型/序列化器的 RedisTemplate Bean，避免泛型不兼容导致的启动失败与外部序列化器破坏读写。
 */
@Slf4j
public class RedisTokenStore implements SharedEvictionTokenStore {

    private static final String TOKEN_SUFFIX = "token:";

    private static final String EVICTION_COOLDOWN_SUFFIX = "eviction-cooldown:";

    // 与读到的值原子比对后才删除：GET 与 DEL 之间别的实例可能已写入新令牌，无条件 DEL 会误删它。
    // 期望值只传 SHA-1 摘要，令牌明文不进 Redis 命令日志（口径同 RedisLockProvider 的比对解锁）
    private static final DefaultRedisScript<Long> DELETE_IF_UNCHANGED = new DefaultRedisScript<>(
            "local v = redis.call('get', KEYS[1]) "
            + "if v and redis.sha1hex(v) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    // 按 accessToken 比对后删除：迟到的 401 只应删掉它真正用过的那个令牌。
    // 值仍是固定类型的 JSON（兼容早期带 @class 的条目），比对的是 accessToken 字段的 SHA-1
    private static final DefaultRedisScript<Long> DELETE_IF_TOKEN_MATCHES = new DefaultRedisScript<>(
            "local cooldown = KEYS[2] "
            + "if cooldown and redis.call('exists', cooldown) == 1 then return 2 end "
            + "local v = redis.call('get', KEYS[1]) "
            + "if not v then return 0 end "
            + "if ARGV[1] ~= '' then "
            + "  local ok, t = pcall(cjson.decode, v) "
            + "  if not ok or type(t) ~= 'table' or type(t.accessToken) ~= 'string' "
            + "      or redis.sha1hex(t.accessToken) ~= ARGV[1] then return 0 end "
            + "end "
            + "if cooldown then redis.call('psetex', cooldown, ARGV[2], '1') end "
            + "return redis.call('del', KEYS[1])",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    private final String keyPrefix;

    public RedisTokenStore(RedisConnectionFactory connectionFactory, FeignAuthProperties.Redis redis) {
        this(new StringRedisTemplate(connectionFactory), redis);
    }

    public RedisTokenStore(StringRedisTemplate redisTemplate, FeignAuthProperties.Redis redis) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = redis.getKeyPrefix();
    }

    /** 包内可见，供单元测试校验模板装配。 */
    StringRedisTemplate getRedisTemplate() {
        return this.redisTemplate;
    }

    /**
     * {@inheritDoc}
     * <p>Redis 按键 TTL 清理过期数据；读取到已过期或无法反序列化的条目时，仅当键里仍是本次读到的
     * 那个值才删除并返回 null，避免误删其他实例在 GET 与 DEL 之间写入的新令牌。
     */
    @Override
    public OAuth2AccessToken get(String key) {
        String fullKey = keyPrefix + TOKEN_SUFFIX + key;
        String value;
        try {
            value = redisTemplate.opsForValue().get(fullKey);
        }
        catch (SerializationException ex) {
            // 模板层反序列化失败时拿不到原始值做比对，贸然删除会误伤并发写入的新令牌
            log.warn("FeignAuth [redis-store] cannot read key '{}' ({}), leaving it to expire",
                    fullKey, ex.getClass().getSimpleName());
            return null;
        }
        if (value == null || value.isEmpty()) {
            return null;
        }

        OAuth2AccessToken token;
        try {
            token = JsonUtils.fromJson(value, OAuth2AccessToken.class);
        }
        catch (IllegalArgumentException ex) {
            // 坏值（非法 JSON/旧格式/其他业务的 JSON）会让每次请求都静默重新拉取令牌，
            // 比对后删除，再由 put 以正确格式覆盖
            Throwable cause = ex.getCause();
            String errorType = (cause == null ? ex : cause).getClass().getSimpleName();
            log.warn("FeignAuth [redis-store] cannot deserialize key '{}' ({}), attempting conditional cleanup",
                    fullKey, errorType);
            deleteIfUnchanged(fullKey, value);
            return null;
        }
        if (token != null && token.isExpired()) {
            deleteIfUnchanged(fullKey, value);
            return null;
        }
        return token;
    }

    /**
     * {@inheritDoc}
     * <p>写入令牌 JSON 并同步设置 Redis 键 TTL；不合法的非正 TTL 按 1 秒处理。
     */
    @Override
    public void put(String key, OAuth2AccessToken token) {
        // SETEX 拒绝 ttl <= 0，因此回退到最短的合法过期时间
        long ttl = Math.max(1L, token.getTtl());
        redisTemplate.opsForValue().set(keyPrefix + TOKEN_SUFFIX + key, JsonUtils.toJson(token), ttl, TimeUnit.SECONDS);
    }

    /** {@inheritDoc} */
    @Override
    public boolean remove(String key) {
        // 与 RedisLockProvider 一致的兜底：模板由使用方注入，Boolean 结果可能为 null，拆箱前挡掉
        return Boolean.TRUE.equals(redisTemplate.delete(keyPrefix + TOKEN_SUFFIX + key));
    }

    /**
     * {@inheritDoc}
     * <p>Lua 脚本内比对 accessToken 后删除：缓存里已是别的令牌（被并发刷新）时不动它。
     */
    @Override
    public boolean remove(String key, String expectedAccessToken) {
        if (expectedAccessToken == null) {
            return remove(key);
        }
        Long deleted = redisTemplate.execute(DELETE_IF_TOKEN_MATCHES,
                Collections.singletonList(keyPrefix + TOKEN_SUFFIX + key), sha1Hex(expectedAccessToken));
        return Long.valueOf(1L).equals(deleted);
    }

    @Override
    public EvictionResult evict(String key, String expectedAccessToken, long cooldownMillis) {
        String tokenKey = keyPrefix + TOKEN_SUFFIX + key;
        String expectedHash = expectedAccessToken == null ? "" : sha1Hex(expectedAccessToken);
        Long result = redisTemplate.execute(DELETE_IF_TOKEN_MATCHES,
                Arrays.asList(tokenKey, evictionCooldownKey(key, tokenKey)), expectedHash,
                Long.toString(cooldownMillis));
        if (Long.valueOf(1L).equals(result)) {
            return EvictionResult.EVICTED;
        }
        if (Long.valueOf(2L).equals(result)) {
            return EvictionResult.SUPPRESSED;
        }
        if (Long.valueOf(0L).equals(result)) {
            return EvictionResult.NOT_REMOVED;
        }
        throw new IllegalStateException("Unexpected Redis token eviction result: " + result);
    }

    /** 保持现有令牌键名，并让冷却键与它落在同一个 Redis Cluster slot。 */
    private String evictionCooldownKey(String key, String tokenKey) {
        int open = tokenKey.indexOf('{');
        int close = open < 0 ? -1 : tokenKey.indexOf('}', open + 1);
        String tag;
        if (close > open + 1) {
            tag = tokenKey.substring(open + 1, close);
        }
        else if (tokenKey.indexOf('}') < 0) {
            tag = tokenKey;
        }
        else {
            tag = SlotTags.BY_SLOT[ClusterSlotHashUtil.calculateSlot(tokenKey.getBytes(StandardCharsets.UTF_8))];
        }
        if (open >= 0 && open < keyPrefix.length() && (close <= open + 1 || close >= keyPrefix.length())) {
            return "{" + tag + "}:" + keyPrefix + EVICTION_COOLDOWN_SUFFIX + key;
        }
        return keyPrefix + EVICTION_COOLDOWN_SUFFIX + "{" + tag + "}:" + key;
    }

    /** 为无法直接用作 hash tag 的键，按 slot 选择一个只含数字的等价 tag。 */
    private static final class SlotTags {
        private static final String[] BY_SLOT = build();

        private static String[] build() {
            String[] tags = new String[16_384];
            int remaining = tags.length;
            for (int candidate = 0; remaining > 0; candidate++) {
                String tag = Integer.toString(candidate);
                int slot = ClusterSlotHashUtil.calculateSlot(tag);
                if (tags[slot] == null) {
                    tags[slot] = tag;
                    remaining--;
                }
            }
            return tags;
        }
    }

    /** 仅当键里仍是本次读到的值时才删除；重复的清理逻辑集中在此。 */
    private void deleteIfUnchanged(String fullKey, String value) {
        redisTemplate.execute(DELETE_IF_UNCHANGED, Collections.singletonList(fullKey), sha1Hex(value));
    }

    /** SHA-1 十六进制摘要；期望值不进 Redis 命令日志，故不直接传令牌明文。 */
    private static String sha1Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        }
        catch (NoSuchAlgorithmException ex) {
            // SHA-1 是 JDK 必须实现的算法
            throw new IllegalStateException("SHA-1 not available", ex);
        }
    }
}
