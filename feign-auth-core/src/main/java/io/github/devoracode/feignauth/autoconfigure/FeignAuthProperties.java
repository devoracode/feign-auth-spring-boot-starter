package io.github.devoracode.feignauth.autoconfigure;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.support.AuthType;
import io.github.devoracode.feignauth.support.HttpTimeouts;
import io.github.devoracode.feignauth.support.PathUtils;
import feign.Request;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * feign-auth-spring-boot-starter 的配置属性。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Getter
@Setter
@Slf4j
@ConfigurationProperties(prefix = "feign-auth")
public class FeignAuthProperties implements InitializingBean {

    /** 缓存和锁配置。例：{@code properties.getCache().setProvider("redis")}。 */
    private Cache cache = new Cache();

    /** 取号 HTTP 客户端配置。例：{@code properties.getHttp().setMaxTotal(100)}。 */
    private Http http = new Http();

    /** 未匹配服务时是否拒绝请求。例：{@code properties.setFailOnNoMatch(false); properties.isFailOnNoMatch();}。 */
    private boolean failOnNoMatch = true;

    /**
     * 以逻辑名称为键的服务配置。例：{@code properties.setServices(services); properties.getServices().get("orders");}。
     * <p>用 {@link LinkedHashMap} 保留插入顺序：程序化装配时服务清单按配置顺序输出，
     * Spring 绑定把配置合并进这个实例后也仍是 {@code LinkedHashMap}，不会退化成哈希序。
     */
    private Map<String, Service> services = new LinkedHashMap<>();

    /**
     * 在绑定完成后校验 HTTP、缓存和各服务的鉴权选项，错误消息会指出具体配置键。
     * <p>Spring 自动调用；在容器外组装配置时可调用 {@code properties.afterPropertiesSet()}。
     * @throws FeignAuthConfigurationException 配置值非法
     */
    @Override
    public void afterPropertiesSet() {
        validateHttp(this.getHttp());
        validateCacheProvider(this.getCache());
        if (isRedisProvider(this.getCache())) {
            validateRedis(this.getCache().getRedis());
        }
        warnIfTokenRequestExceedsLockBudget(this.getHttp(), this.getCache());
        if (this.services != null) {
            this.services.forEach(FeignAuthProperties::validateService);
        }
    }

    /** 校验取号 HTTP 超时和连接池上限，避免非法值在建池或请求时才暴露。 */
    private static void validateHttp(Http http) {
        HttpTimeouts.requirePositive("feign-auth.http.connect-timeout", http.getConnectTimeout());
        HttpTimeouts.requirePositive("feign-auth.http.connection-request-timeout", http.getConnectionRequestTimeout());
        HttpTimeouts.requirePositive("feign-auth.http.socket-timeout", http.getSocketTimeout());
        requirePositive("feign-auth.http.max-total", http.getMaxTotal());
        requirePositive("feign-auth.http.default-max-per-route", http.getDefaultMaxPerRoute());
    }

    /**
     * 校验 Redis 键前缀与锁参数；允许只尝试一次，但锁租期必须为正。
     *
     * <p>只在 {@code cache.provider=redis} 时调用：local 模式下 Redis 配置不会被任何 Bean 读取，
     * 写错也不该拦住启动，否则使用方得为一段未启用的配置维持正确值。
     */
    private static void validateRedis(Redis redis) {
        if (!"lua".equalsIgnoreCase(redis.getMode()) && !redis.usesCommands()) {
            throw invalid("feign-auth.cache.redis.mode", redis.getMode(), "must be either 'lua' or 'commands'");
        }
        if (redis.getKeyPrefix() == null) {
            throw invalid("feign-auth.cache.redis.key-prefix", null, "must not be null");
        }
        int maxRetries = redis.getLockMaxRetries();
        if (maxRetries < 0) {
            throw invalid("feign-auth.cache.redis.lock-max-retries", maxRetries, "must not be negative");
        }
        requirePositive("feign-auth.cache.redis.lock-ttl-seconds", redis.getLockTtlSeconds());
        HttpTimeouts.requirePositive("feign-auth.cache.redis.lock-wait-timeout", redis.getLockWaitTimeout());
    }

    /**
     * 启动期把「取号最坏耗时」与当前锁的预算对一遍：最坏耗时是三个 HTTP 超时之和
     * （等连接池 + 建连 + 读响应，三段可以依次耗尽）。
     *
     * <p>Redis 锁是一次性租期（{@code SETNX uuid EX lock-ttl-seconds}），取号在锁的保护下同步进行；
     * 租期短于最坏耗时时锁会在回调中途到期，别的实例能拿到锁并重复取一次号，令牌端点流量翻倍，
     * 而这正是这把锁要防的事。本地锁没有租期（{@code ReentrantLock} 持有到回调结束），但有固定
     * 10 秒的等待上限，超时后同键的并发调用会直接失败，防击穿逻辑把「等缓存」变成了「等失败」。
     *
     * <p>两种情况都只记 WARN 不拦启动：配置本身仍能工作，拦启动会让升级直接失败。
     */
    private static void warnIfTokenRequestExceedsLockBudget(Http http, Cache cache) {
        long connectionRequestMillis = HttpTimeouts.toMillis("feign-auth.http.connection-request-timeout",
                http.getConnectionRequestTimeout());
        long connectMillis = HttpTimeouts.toMillis("feign-auth.http.connect-timeout", http.getConnectTimeout());
        long socketMillis = HttpTimeouts.toMillis("feign-auth.http.socket-timeout", http.getSocketTimeout());
        long worstCaseMillis = connectionRequestMillis + connectMillis + socketMillis;
        if (isRedisProvider(cache)) {
            long leaseSeconds = cache.getRedis().getLockTtlSeconds();
            if (leaseSeconds * 1000L < worstCaseMillis && log.isWarnEnabled()) {
                log.warn("FeignAuth: feign-auth.cache.redis.lock-ttl-seconds={}s ({}ms) is shorter than the worst-case"
                    + " token request time ({}ms = feign-auth.http.connection-request-timeout {}ms + connect-timeout {}ms"
                    + " + socket-timeout {}ms); the Redis lock may expire while the token is being fetched, and"
                    + " another instance may fetch a duplicate token", leaseSeconds, leaseSeconds * 1000L,
                    worstCaseMillis, connectionRequestMillis, connectMillis, socketMillis);
            }
            return;
        }
        if (worstCaseMillis > 10_000L && log.isWarnEnabled()) {
            log.warn("FeignAuth: worst-case token request time ({}ms) exceeds the fixed local lock wait"
                + " (10000ms); concurrent callers on the same cache key will fail while a slow token"
                + " fetch is in progress; reduce feign-auth.http.* timeouts if the IdP is normally slow",
                worstCaseMillis);
        }
    }

    /** {@code cache.provider} 是否为 redis；与 Bean 装配条件一致，忽略大小写。 */
    private static boolean isRedisProvider(Cache cache) {
        return "redis".equalsIgnoreCase(cache.getProvider());
    }

    /**
     * {@code cache.provider} 只有 local/redis 两个取值：拼错时两组 Bean 的条件都不成立，
     * 使用方只会看到「没有 RedisConnectionFactory」这条与根因无关的消息，故在此按实际值拦住。
     * 比较用 {@code equalsIgnoreCase}——{@code @ConditionalOnProperty} 的 havingValue 就是这么匹配的，
     * 收紧成区分大小写会反过来拒掉本来能正常装配的配置。
     */
    private static void validateCacheProvider(Cache cache) {
        String provider = cache.getProvider();
        if (!"local".equalsIgnoreCase(provider) && !"redis".equalsIgnoreCase(provider)) {
            throw invalid("feign-auth.cache.provider", provider, "must be either 'local' or 'redis'");
        }
    }

    /**
     * 校验单个服务的令牌时效、过期状态、客户端认证方式、路径前缀及 OAuth2 客户端 ID 的唯一性。
     */
    private static void validateService(String name, Service service) {
        if (service == null) {
            return;
        }
        validateServiceName(name);
        validateServiceBaseUrl(name, service);
        validateServiceRetry(name, service.getRetry());
        if (service.getAuth() == null) {
            return;
        }
        Auth auth = service.getAuth();
        String keyPrefix = "feign-auth.services." + name + ".auth.";
        if (auth.getExpireAheadSeconds() < 0L) {
            throw invalid(keyPrefix + "expire-ahead-seconds", auth.getExpireAheadSeconds(), "must not be negative");
        }
        Long tokenExpiresInSeconds = auth.getTokenExpiresInSeconds();
        if (tokenExpiresInSeconds != null && tokenExpiresInSeconds <= 0L) {
            throw invalid(keyPrefix + "token-expires-in-seconds", tokenExpiresInSeconds, "must be greater than 0");
        }
        validateExpiredTokenStatuses(keyPrefix, auth);
        validateClientAuthentication(keyPrefix, auth);
        validatePathPrefixes(keyPrefix + "path-prefixes", auth.getPathPrefixes());
        validateClients(keyPrefix + "clients", auth);
    }

    /** 校验服务级重试策略、退避参数、失败类型、方法和路径白名单。 */
    private static void validateServiceRetry(String name, Retry retry) {
        String keyPrefix = "feign-auth.services." + name + ".retry.";
        if (retry == null) {
            throw invalid(keyPrefix.substring(0, keyPrefix.length() - 1), null, "must not be null");
        }
        if (retry.getStrategy() == null) {
            throw invalid(keyPrefix + "strategy", null, "must be DEFAULT or NEVER_RETRY");
        }
        if (retry.getMaxAttempts() < 1) {
            throw invalid(keyPrefix + "max-attempts", retry.getMaxAttempts(), "must be greater than or equal to 1");
        }
        HttpTimeouts.requirePositive(keyPrefix + "initial-backoff", retry.getInitialBackoff());
        HttpTimeouts.requirePositive(keyPrefix + "max-backoff", retry.getMaxBackoff());
        long initialBackoffMillis = HttpTimeouts.toMillis(keyPrefix + "initial-backoff", retry.getInitialBackoff());
        long maxBackoffMillis = HttpTimeouts.toMillis(keyPrefix + "max-backoff", retry.getMaxBackoff());
        requirePositive(keyPrefix + "initial-backoff", initialBackoffMillis);
        requirePositive(keyPrefix + "max-backoff", maxBackoffMillis);
        if (initialBackoffMillis > maxBackoffMillis) {
            throw invalid(keyPrefix + "initial-backoff", retry.getInitialBackoff(),
                    "must not be greater than max-backoff");
        }
        if (retry.getRetryOn() == null) {
            throw invalid(keyPrefix + "retry-on", null, "must not be null");
        }
        if (retry.getAlwaysRetryMethods() != null) {
            for (String method : retry.getAlwaysRetryMethods()) {
                validateRetryMethod(keyPrefix + "always-retry-methods", method);
            }
        }
        if (retry.getPathPrefixes() != null) {
            for (Map.Entry<String, List<String>> entry : retry.getPathPrefixes().entrySet()) {
                String method = validateRetryMethod(keyPrefix + "path-prefixes", entry.getKey());
                validatePathPrefixes(keyPrefix + "path-prefixes." + method, entry.getValue());
            }
        }
    }

    /** 将配置中的 HTTP 方法名按 Feign 枚举校验，避免拼写错误静默禁用白名单。 */
    private static String validateRetryMethod(String key, String method) {
        if (StringUtils.isBlank(method)) {
            throw invalid(key, method, "must contain valid HTTP method names");
        }
        String normalized = method.trim().toUpperCase(Locale.ROOT);
        try {
            return Request.HttpMethod.valueOf(normalized).name();
        }
        catch (IllegalArgumentException ex) {
            throw invalid(key, method, "must contain valid HTTP method names");
        }
    }

    private static void validateClients(String keyPrefix, Auth auth) {
        List<Client> clients = auth.getClients();
        if (clients == null) {
            return;
        }
        boolean oauth2 = auth.isOAuth2();
        Map<String, Integer> clientIndexesById = new HashMap<>();
        for (int i = 0; i < clients.size(); i++) {
            Client client = clients.get(i);
            if (client == null) {
                continue;
            }
            String clientKey = keyPrefix + "[" + i + "]";
            validatePathPrefixes(clientKey + ".path-prefixes", client.getPathPrefixes());
            String id = client.getId();
            if (oauth2 && StringUtils.isNotBlank(id)) {
                Integer firstIndex = clientIndexesById.putIfAbsent(id, i);
                if (firstIndex != null) {
                    throw invalid(clientKey + ".id", id,
                            "must be unique within the OAuth2 service; already used by "
                                    + keyPrefix + "[" + firstIndex + "].id");
                }
            }
        }
    }

    /**
     * 空白前缀 normalize 后落进 {@code "/"} 兜底分支：一条笔误的空串会让该凭证悄悄匹配所有路径，
     * 等于扩大了凭证的使用范围，故在启动期点名拦住。null 元素同样落进兜底分支，一并拒绝；
     * 只有 query、重复斜杠等缺少实际路径段的前缀也会归一化成根路径，同样拒绝。
     * 显式的 {@code "/"} 仍是文档声明的兜底写法。
     */
    private static void validatePathPrefixes(String key, List<String> prefixes) {
        if (prefixes == null) {
            return;
        }
        for (String prefix : prefixes) {
            if (prefix == null || StringUtils.isBlank(prefix)) {
                throw invalid(key, prefix, "must not contain blank entries; use '/' to match all paths");
            }
            if (!"/".equals(prefix) && "/".equals(PathUtils.normalizeRequestPath(prefix))) {
                throw invalid(key, prefix, "must contain a path segment; use '/' to match all paths");
            }
        }
    }

    /**
     * 校验服务名不含冒号；服务名是令牌缓存键与锁键的前缀定界符，含冒号会让不同服务拼出同一个键。
     * <p>例：{@code feign-auth.services.order.base-url} 中的 {@code order} 为服务名。
     * @param name 服务名，可为 {@code null}
     * @throws FeignAuthConfigurationException 服务名含冒号
     */
    private static void validateServiceName(String name) {
        if (name != null && name.indexOf(':') >= 0) {
            throw invalid("feign-auth.services." + name, name, "must not contain ':'");
        }
    }

    /**
     * 检查服务的 {@code base-url} 是否能用于匹配。
     *
     * <p>匹配请求时比较的是 authority（{@code scheme://host:port}），请求侧必然是带 scheme 和 host 的
     * http(s) 绝对地址。因此 {@code base-url} 为空、不是绝对地址、或不是 http(s) 的服务，
     * 永远匹配不到任何请求——它不是「配错了」，而是「配了但没生效」。
     *
     * <p>这里在启动期就拦住并点名配置键，理由与 {@code cache.provider} 一致：否则使用方只能在
     * 「no service config matched」这条与根因无关的消息里看到一串服务名，定位不到是哪个服务没配上。
     * {@code base-url} 是匹配的前提，缺了它这个服务项没有任何意义。
     */
    private static void validateServiceBaseUrl(String name, Service service) {
        String key = "feign-auth.services." + name + ".base-url";
        String baseUrl = service.getBaseUrl();
        if (StringUtils.isBlank(baseUrl)) {
            throw invalid(key, baseUrl, "must not be blank");
        }
        String authority = PathUtils.parseBaseUrl(baseUrl).getAuthority();
        if (authority == null) {
            throw invalid(key, baseUrl,
                    "must be an absolute URL with scheme and host, e.g. https://api.example.com");
        }
        if (!authority.startsWith("http://") && !authority.startsWith("https://")) {
            throw invalid(key, baseUrl, "must use http or https");
        }
    }

    /**
     * {@code client-authentication} 只有 auto/basic/parameters 三个取值：拼错时取号会静默退回默认行为
     * （GET 用 Basic、POST 用参数），使用方以为切换了认证方式却没有任何提示，故在启动期点名拦住。
     */
    private static void validateClientAuthentication(String keyPrefix, Auth auth) {
        String mode = StringUtils.trimToEmpty(auth.getClientAuthentication());
        if (!"auto".equalsIgnoreCase(mode) && !"basic".equalsIgnoreCase(mode)
                && !"parameters".equalsIgnoreCase(mode)) {
            throw invalid(keyPrefix + "client-authentication", auth.getClientAuthentication(),
                    "must be one of 'auto' (GET uses basic, POST uses parameters), 'basic', 'parameters'");
        }
    }

    /**
     * {@code expired-token-statuses} 有两个消费位置：HTTP 响应状态码匹配，以及配置了
     * {@code response-status-field} 时对响应体字段值的匹配——后者允许是 10001 / -1 这类
     * 业务状态码（见 README「过期令牌的识别」）。因此只在未配置 {@code response-status-field}
     * 时才按 HTTP 码范围校验：此时列表只会与 HTTP 码比较，范围外的值必然是笔误；
     * 配置了业务码字段则一律放行，仅禁止 null 元素。
     */
    private static void validateExpiredTokenStatuses(String keyPrefix, Auth auth) {
        List<Integer> statuses = auth.getExpiredTokenStatuses();
        if (statuses == null) {
            return;
        }
        boolean businessStatusCodeEnabled = StringUtils.isNotBlank(auth.getResponseStatusField());
        for (Integer status : statuses) {
            if (status == null) {
                throw invalid(keyPrefix + "expired-token-statuses", null, "must not contain null");
            }
            if (!businessStatusCodeEnabled && (status < 100 || status > 599)) {
                throw invalid(keyPrefix + "expired-token-statuses", status,
                        "must be an HTTP status code between 100 and 599; business status codes such as"
                                + " 10001 are allowed only together with response-status-field");
            }
        }
    }

    /** 拒绝为零或负数的配置项，并在异常中带上配置键。 */
    private static void requirePositive(String key, long value) {
        if (value <= 0) {
            throw invalid(key, value, "must be greater than 0");
        }
    }

    /** 统一配置异常的文案，保留配置键、收到的值和合法范围。 */
    private static FeignAuthConfigurationException invalid(String key, Object value, String requirement) {
        return new FeignAuthConfigurationException(
                "FeignAuth: invalid configuration " + key + "=" + value + ", " + requirement);
    }

    /**
     * 替换缓存配置；传入 {@code null} 时恢复默认配置。
     * <p>例：{@code properties.setCache(new FeignAuthProperties.Cache())}。
     * @param cache 缓存配置，可为 {@code null}
     */
    public void setCache(Cache cache) {
        this.cache = cache == null ? new Cache() : cache;
    }

    /**
     * 替换取号 HTTP 客户端配置；传入 {@code null} 时恢复默认配置。
     * <p>例：{@code properties.setHttp(new FeignAuthProperties.Http())}。
     * @param http HTTP 客户端配置，可为 {@code null}
     */
    public void setHttp(Http http) {
        this.http = http == null ? new Http() : http;
    }

    /**
     * OAuth2 令牌请求内置 Apache HttpClient 的连接池与超时配置。
     */
    @Getter
    @Setter
    public static class Http {

        /** 建连超时。例：{@code http.setConnectTimeout(Duration.ofSeconds(2)); http.getConnectTimeout();}。 */
        private Duration connectTimeout = Duration.ofSeconds(5);

        /**
         * 从连接池借用连接的等待上限。
         * <p>例：{@code http.setConnectionRequestTimeout(Duration.ofSeconds(2)); http.getConnectionRequestTimeout();}。
         */
        private Duration connectionRequestTimeout = Duration.ofSeconds(5);

        /** 读取超时。例：{@code http.setSocketTimeout(Duration.ofSeconds(8)); http.getSocketTimeout();}。 */
        private Duration socketTimeout = Duration.ofSeconds(10);

        /** 连接池总上限。例：{@code http.setMaxTotal(100); http.getMaxTotal();}。 */
        private int maxTotal = 200;

        /** 单路由连接上限。例：{@code http.setDefaultMaxPerRoute(20); http.getDefaultMaxPerRoute();}。 */
        private int defaultMaxPerRoute = 50;

    }

    /**
     * 单个服务的 Feign 请求重试配置。
     *
     * <p>未配置 retry 时整组字段使用下列默认值，因此每个服务只需覆盖需要改变的项。
     *
     * @since 2.2.0
     */
    @Getter
    @Setter
    public static class Retry {

        /**
         * 重试策略。{@code DEFAULT} 使用 Feign {@code Retryer.Default} 的退避与次数行为，
         * {@code NEVER_RETRY} 对应 Feign {@code Retryer.NEVER_RETRY}。
         */
        private Strategy strategy = Strategy.DEFAULT;

        /** 单次调用包含首次请求在内的最大尝试次数。例：{@code retry.setMaxAttempts(3)}。 */
        private int maxAttempts = 2;

        /** 首次重试前的退避时间。Feign 会按尝试次数递增，并受 {@code maxBackoff} 限制。 */
        private Duration initialBackoff = Duration.ofMillis(100);

        /** 单次退避等待上限。 */
        private Duration maxBackoff = Duration.ofSeconds(1);

        /** 允许触发重试的失败类型。 */
        private RetryOn retryOn = new RetryOn();

        /** 无需配置路径即可重放的方法；默认只包含不会产生业务副作用的读取方法。 */
        private List<String> alwaysRetryMethods = new ArrayList<>(Arrays.asList("GET", "HEAD", "OPTIONS"));

        /**
         * 按方法附加的可重放路径前缀，路径相对于该服务的 {@code base-url}。
         * <p>例：{@code path-prefixes.POST: ["/api/search"]}。
         */
        private Map<String, List<String>> pathPrefixes = new LinkedHashMap<>();

        /**
         * 替换失败类型配置；传入 {@code null} 时恢复默认配置。
         * @param retryOn 失败类型配置，可为 {@code null}
         */
        public void setRetryOn(RetryOn retryOn) {
            this.retryOn = retryOn == null ? new RetryOn() : retryOn;
        }

        /** 与 Feign {@code Retryer} 对应的内置策略。 */
        public enum Strategy {

            /** 使用 Feign {@code Retryer.Default}。 */
            DEFAULT,

            /** 使用 Feign {@code Retryer.NEVER_RETRY}。 */
            NEVER_RETRY

        }

    }

    /** 服务级重试可接受的失败类型。 */
    @Getter
    @Setter
    public static class RetryOn {

        /** 是否重放已驱逐旧令牌的 OAuth2 过期响应。 */
        private boolean tokenExpired = true;

        /** 是否重放连接失败、读写超时等传输异常。 */
        private boolean transportError = true;

    }

    /** 缓存实现与锁的选型配置。 */
    @Getter
    @Setter
    public static class Cache {

        /** 存储与锁的实现，支持 {@code local} 或 {@code redis}。例：{@code cache.setProvider("redis"); cache.getProvider();}。 */
        private String provider = "local";

        /** 内置 Redis 缓存与锁的配置。例：{@code cache.getRedis().getLockTtlSeconds()}。 */
        private Redis redis = new Redis();

        /**
         * 替换 Redis 配置；传入 {@code null} 时恢复默认配置。
         * <p>例：{@code cache.setRedis(new FeignAuthProperties.Redis())}。
         * @param redis Redis 配置，可为 {@code null}
         */
        public void setRedis(Redis redis) {
            this.redis = redis == null ? new Redis() : redis;
        }

    }

    /** 内置 Redis 缓存与分布式锁的选项。 */
    @Getter
    @Setter
    public static class Redis {

        /** Redis 缓存与锁的实现，可设为 {@code lua} 或 {@code commands}。 */
        private String mode = "lua";

        /** 是否使用普通 Redis 命令。 */
        public boolean usesCommands() {
            return "commands".equalsIgnoreCase(this.mode);
        }

        /** 令牌键与锁键共用的前缀。例：{@code redis.setKeyPrefix("orders:auth:"); redis.getKeyPrefix();}。 */
        private String keyPrefix = "feign-auth:";

        /** 首次尝试之后最多重试几次。例：{@code redis.setLockMaxRetries(0); redis.getLockMaxRetries();}。 */
        private int lockMaxRetries = 60;

        /** 获取锁后租期的秒数。例：{@code redis.setLockTtlSeconds(45); redis.getLockTtlSeconds();}。 */
        private long lockTtlSeconds = 30L;

        /**
         * 获取 Redis 锁的最长等待时间。本地锁固定等待 10 秒，不受此项影响。
         * <p>例：{@code redis.setLockWaitTimeout(Duration.ofSeconds(5)); redis.getLockWaitTimeout();}。
         */
        private Duration lockWaitTimeout = Duration.ofSeconds(10);

    }

    /**
     * 单个第三方服务的配置。
     */
    @Getter
    @Setter
    public static class Service {

        /** 服务地址及可选路径范围。例：{@code service.setBaseUrl("https://api.example.com/v1"); service.getBaseUrl();}。 */
        private String baseUrl;

        /** 服务的鉴权选项。例：{@code service.setAuth(auth); service.getAuth().isOAuth2();}。 */
        private Auth auth = new Auth();

        /** 服务的请求重放策略；未配置字段时使用内置默认值。 */
        private Retry retry = new Retry();

        /**
         * 替换服务重试配置；传入 {@code null} 时恢复默认配置。
         * @param retry 重试配置，可为 {@code null}
         */
        public void setRetry(Retry retry) {
            this.retry = retry == null ? new Retry() : retry;
        }

    }

    /**
     * 服务的鉴权配置。
     */
    @Getter
    @Setter
    public static class Auth {

        /** 认证类型。例：{@code auth.setType("oauth2"); auth.getType();}。 */
        private String type;

        /** OAuth2 取号端点。例：{@code auth.setTokenUrl("https://idp.example.com/token"); auth.getTokenUrl();}。 */
        private String tokenUrl;

        /** 取号 HTTP 方法。例：{@code auth.setMethod("post"); auth.getMethod();}。 */
        private String method = "post";

        /**
         * 客户端凭证的发送方式：{@code auto}（默认）| {@code basic} | {@code parameters}。
         * <p>例：{@code auth.setClientAuthentication("basic"); auth.getClientAuthentication();}。
         */
        private String clientAuthentication = "auto";

        /** OAuth2 令牌的注入头名。例：{@code auth.setTokenHeader("Authorization"); auth.getTokenHeader();}。 */
        private String tokenHeader = "x-token";

        /** API Key 的注入头名。例：{@code auth.setHeaderName("X-Api-Key"); auth.getHeaderName();}。 */
        private String headerName = "Authorization";

        /** 写入鉴权头前加在凭证上的前缀。例：{@code auth.setTokenPrefix("Bearer "); auth.getTokenPrefix();}。 */
        private String tokenPrefix;

        /** API Key 凭证，不应写入日志。例：{@code auth.setValue(apiKey); auth.getValue();}。 */
        private String value;

        /** 提前刷新的秒数。例：{@code auth.setExpireAheadSeconds(15); auth.getExpireAheadSeconds();}。 */
        private long expireAheadSeconds = 60;

        /** 令牌在响应 JSON 中的点分隔路径。例：{@code auth.setTokenField("data.token"); auth.getTokenField();}。 */
        private String tokenField;

        /** 配置的令牌有效期（秒），优先于响应值。例：{@code auth.setTokenExpiresInSeconds(600L); auth.getTokenExpiresInSeconds();}。 */
        private Long tokenExpiresInSeconds;

        /** 可替换令牌请求的字段名。例：{@code auth.setRequestFields(fields); auth.getRequestFields();}。 */
        private RequestFields requestFields = new RequestFields();

        /** 可按路径路由的 OAuth2 客户端。例：{@code auth.setClients(clients); auth.getClients();}。 */
        private List<Client> clients = new ArrayList<>();

        /** API Key 服务的路径前缀。例：{@code auth.setPathPrefixes(prefixes); auth.getPathPrefixes();}。 */
        private List<String> pathPrefixes = new ArrayList<>();

        /** 取号请求的静态头。例：{@code auth.setTokenRequestHeaders(headers); auth.getTokenRequestHeaders();}。 */
        private Map<String, String> tokenRequestHeaders = new HashMap<>();

        /** Feign 业务请求的静态头。例：{@code auth.setRequestHeaders(headers); auth.getRequestHeaders();}。 */
        private Map<String, String> requestHeaders = new HashMap<>();

        /** 触发过期处理的状态码。例：{@code auth.setExpiredTokenStatuses(statuses); auth.getExpiredTokenStatuses();}。 */
        private List<Integer> expiredTokenStatuses = new ArrayList<>();

        /** 响应中可选的业务状态路径。例：{@code auth.setResponseStatusField("data.code"); auth.getResponseStatusField();}。 */
        private String responseStatusField;

        /**
         * 判断是否使用 OAuth2 认证。
         * <p>例：{@code auth.setType("oauth2"); auth.isOAuth2();} 返回 {@code true}。
         * @return 配置的类型是否为 OAuth2
         */
        public boolean isOAuth2() {
            return AuthType.OAUTH2 == AuthType.from(this.type);
        }

        /**
         * 判断是否使用 API Key 认证。
         * <p>例：{@code auth.setType("api-key"); auth.isApiKey();} 返回 {@code true}。
         * @return 配置的类型是否为 API Key
         */
        public boolean isApiKey() {
            return AuthType.API_KEY == AuthType.from(this.type);
        }

        /**
         * 解析实际使用的鉴权头名；空白时 API Key 用 {@code Authorization}，OAuth2 用 {@code x-token}。
         * <p>例：{@code auth.setType("api-key"); auth.resolveHeaderName();} 在未指定头名时返回 {@code Authorization}。
         * @return 实际的鉴权头名
         */
        public String resolveHeaderName() {
            if (isApiKey()) {
                return StringUtils.defaultIfBlank(this.headerName, "Authorization");
            }
            return StringUtils.defaultIfBlank(this.tokenHeader, "x-token");
        }

        /**
         * 判断该服务能否处理没有命中路径前缀的请求。
         * <p>例：{@code auth.setType("api-key"); auth.isFallback();} 在未配置前缀时返回 {@code true}。
         * @return API Key 未限定前缀，或 OAuth2 配有默认客户端时返回 {@code true}
         */
        public boolean isFallback() {
            if (isApiKey()) {
                return this.pathPrefixes == null || this.pathPrefixes.isEmpty();
            }
            if (this.clients == null || this.clients.isEmpty()) {
                return false;
            }
            for (Client client : this.clients) {
                if (client != null && client.isDefaultClient()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 判断状态码是否表示令牌过期；未配置专用列表时使用 {@code 401}、{@code 421}、{@code 423}。
         * <p>例：{@code new FeignAuthProperties.Auth().isExpiredTokenStatus(401)} 返回 {@code true}。
         * @param status HTTP 状态码或配置的业务状态码
         * @return 是否命中过期状态列表
         */
        public boolean isExpiredTokenStatus(int status) {
            if (this.expiredTokenStatuses != null && !this.expiredTokenStatuses.isEmpty()) {
                return this.expiredTokenStatuses.contains(status);
            }
            return status == 401 || status == 421 || status == 423;
        }

    }

    /**
     * OAuth2 令牌请求载荷的自定义字段名。
     */
    @Getter
    @Setter
    public static class RequestFields {

        /** 客户端 ID 的参数名。例：{@code fields.setClientId("clientId"); fields.getClientId();}。 */
        private String clientId;

        /** 客户端密钥的参数名。例：{@code fields.setClientSecret("clientSecret"); fields.getClientSecret();}。 */
        private String clientSecret;

        /** 授权模式的参数名。例：{@code fields.setGrantType("grantType"); fields.getGrantType();}。 */
        private String grantType;

    }

    /**
     * OAuth2 客户端凭证配置。
     */
    @Getter
    @Setter
    public static class Client {

        /** OAuth2 客户端 ID。例：{@code client.setId("orders-client"); client.getId();}。 */
        private String id;

        /** OAuth2 客户端密钥，不应写入日志。例：{@code client.setSecret(secret); client.getSecret();}。 */
        private String secret;

        /** 申请令牌的授权模式。例：{@code client.setGrantType("client_credentials"); client.getGrantType();}。 */
        private String grantType;

        /** 客户端相对于服务基础路径的匹配前缀。例：{@code client.setPathPrefixes(prefixes); client.getPathPrefixes();}。 */
        private List<String> pathPrefixes = new ArrayList<>();

        /**
         * 判断该客户端是否是未匹配具体前缀时的兜底项。
         * <p>例：{@code new FeignAuthProperties.Client().isDefaultClient()} 返回 {@code true}。
         * @return 未配置任何路径前缀时返回 {@code true}
         */
        public boolean isDefaultClient() {
            return this.pathPrefixes == null || this.pathPrefixes.isEmpty();
        }

    }

}
