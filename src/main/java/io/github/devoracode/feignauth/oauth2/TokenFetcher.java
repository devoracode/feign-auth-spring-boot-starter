package io.github.devoracode.feignauth.oauth2;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.Assert;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 为已配置的 Feign 服务提供带缓存的 OAuth2 访问令牌。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Slf4j
public class TokenFetcher {

	// 持续 401 场景下，每次都清缓存重试会形成 401->刷新->401 风暴并轰击 IdP，
	// 故对同一缓存键的淘汰做硬编码冷却
	private static final long EVICT_COOLDOWN_MILLIS = TimeUnit.SECONDS.toMillis(30);

	private final FeignAuthProperties properties;

	private final OAuth2ClientMatcher clientMatcher;

	private final OAuth2TokenRequestClient tokenRequestClient;

	private final TokenStore tokenStore;

	private final LockProvider lockProvider;

	/** 各缓存键最近一次淘汰令牌的时间戳（毫秒），用于冷却判定。
	 *  冷却窗口硬编码 30 秒且没有时钟注入口，「冷却已过」那一半分支由 FeignAuthErrorDecoderTest 反射写入旧时间戳覆盖 */
	private final Map<String, Long> lastEvictionMillis = new ConcurrentHashMap<>();

	public TokenFetcher(FeignAuthProperties properties, OAuth2ClientMatcher clientMatcher,
			OAuth2TokenRequestClient tokenRequestClient, TokenStore tokenStore,
			            LockProvider lockProvider) {
		Assert.notNull(properties, "properties must not be null");
		Assert.notNull(clientMatcher, "clientMatcher must not be null");
		Assert.notNull(tokenRequestClient, "tokenRequestClient must not be null");
		Assert.notNull(tokenStore, "tokenStore must not be null");
		Assert.notNull(lockProvider, "lockProvider must not be null");
		this.properties = properties;
		this.clientMatcher = clientMatcher;
		this.tokenRequestClient = tokenRequestClient;
		this.tokenStore = tokenStore;
		this.lockProvider = lockProvider;
	}

	/**
	 * 返回给定服务与请求路径对应的有效 OAuth2 访问令牌。
	 * <p>例：{@code String token = fetcher.getToken("orders", "/orders/42")}。
	 * @param serviceName 逻辑服务名
	 * @param requestPath 用于 Client 匹配的路径，不含服务 {@code base-url} 的基础目录
	 * @return 非空的访问令牌
	 * @throws FeignAuthConfigurationException 服务或客户端的鉴权配置非法
	 * @throws FeignAuthTokenException 缓存、取号或锁操作失败
	 */
	public String getToken(String serviceName, String requestPath) {
		FeignAuthProperties.Service service = getRequiredService(serviceName);
		FeignAuthProperties.Auth auth = service.getAuth();
		if (auth == null || !auth.isOAuth2()) {
			throw new FeignAuthConfigurationException("Service '" + serviceName + "' is not OAuth2 mode");
		}

		FeignAuthProperties.Client client = resolveClient(serviceName, service, requestPath);
		return getCachedOrFetch(serviceName, service, client);
	}

	/**
	 * 使按给定请求路径选定的已缓存 OAuth2 访问令牌失效。
	 * <p>同一缓存键在 30 秒冷却期内重复调用会被抑制，以防止持续 401
	 * 场景下反复清缓存、刷新令牌并轰击 IdP。
	 * <p>例：{@code boolean removed = fetcher.invalidateToken("orders", "/orders/42")}。
	 * @param serviceName 逻辑服务名
	 * @param requestPath 与取令牌时相同的 Client 匹配路径，不含服务 {@code base-url} 的基础目录
	 * @return 成功移除时返回 {@code true}；非 OAuth2、处于冷却期或未命中时返回 {@code false}
	 * @throws FeignAuthConfigurationException 服务不存在或客户端路由配置非法
	 * @throws FeignAuthTokenException 缓存驱逐失败
	 */
	public boolean invalidateToken(String serviceName, String requestPath) {
		FeignAuthProperties.Service service = getRequiredService(serviceName);
		FeignAuthProperties.Auth auth = service.getAuth();
		if (auth == null || !auth.isOAuth2()) {
			return false;
		}

		FeignAuthProperties.Client client = resolveClient(serviceName, service, requestPath);
		String cacheKey = buildCacheKey(serviceName, client);
		long now = System.currentTimeMillis();
		Long lastEviction = this.lastEvictionMillis.get(cacheKey);
		if (lastEviction != null && now - lastEviction < EVICT_COOLDOWN_MILLIS) {
			if (log.isWarnEnabled()) {
				log.warn("FeignAuth [oauth2] eviction suppressed by cooldown: service='{}', clientId='{}'",
						serviceName, client.getId());
			}
			return false;
		}
		boolean removed = removeCachedToken(serviceName, client, cacheKey);
		// 只在真正驱逐到令牌时才起算冷却：空转的淘汰（缓存已按 TTL 自行过期）或 remove 抛异常
		// 都不该写入时间戳，否则会把随后确实能驱逐成功的尝试一并锁死 30 秒
		if (removed) {
			this.lastEvictionMillis.put(cacheKey, now);
			if (log.isInfoEnabled()) {
				log.info("FeignAuth [oauth2] token evicted for service='{}', clientId='{}'",
						serviceName, client.getId());
			}
		}
		return removed;
	}

	/**
	 * 驱逐缓存令牌，并把存储层故障收敛为 {@link FeignAuthTokenException}。
	 *
	 * <p>Redis 连接失败、序列化异常等都是 spring-data 的 RuntimeException，此前会原样穿过
	 * {@code FeignAuthStatusHandler} 交给业务方：调用方看到的是与鉴权无关的异常类型，
	 * 无法用 starter 声明的异常做统一降级。cause 一律保留，真实原因仍可读出。
	 */
	private boolean removeCachedToken(String serviceName, FeignAuthProperties.Client client, String cacheKey) {
		try {
			return this.tokenStore.remove(cacheKey);
		}
		// starter 自己声明的两类异常原样透传，避免被下面二次包装成「驱逐失败」
		// （与 RedisLockProvider 对 FeignAuthTokenException 的处理保持一致）
		catch (FeignAuthTokenException | FeignAuthConfigurationException ex) {
			throw ex;
		}
		// 按 RuntimeException 收敛而不是 DataAccessException：TokenStore 并不绑定 Redis，
		// 本地实现与使用方自建实现抛出的异常类型各不相同
		catch (RuntimeException ex) {
			throw new FeignAuthTokenException("FeignAuth: token eviction failed for service='" + serviceName
					+ "', clientId='" + client.getId() + "': " + ex.getMessage(), ex);
		}
	}

	/** 读取缓存，并把存储层故障收敛为 {@link FeignAuthTokenException}。 */
	private OAuth2AccessToken getCachedToken(String serviceName, FeignAuthProperties.Client client, String cacheKey) {
		try {
			return this.tokenStore.get(cacheKey);
		}
		catch (FeignAuthTokenException | FeignAuthConfigurationException ex) {
			throw ex;
		}
		catch (RuntimeException ex) {
			throw new FeignAuthTokenException("FeignAuth: token cache read failed for service='" + serviceName
					+ "', clientId='" + client.getId() + "': " + ex.getMessage(), ex);
		}
	}

	/** 写入缓存，并把存储层故障收敛为 {@link FeignAuthTokenException}。 */
	private void putCachedToken(String serviceName, FeignAuthProperties.Client client, String cacheKey,
			OAuth2AccessToken token) {
		try {
			this.tokenStore.put(cacheKey, token);
		}
		catch (FeignAuthTokenException | FeignAuthConfigurationException ex) {
			throw ex;
		}
		catch (RuntimeException ex) {
			throw new FeignAuthTokenException("FeignAuth: token cache write failed for service='" + serviceName
					+ "', clientId='" + client.getId() + "': " + ex.getMessage(), ex);
		}
	}

	/**
	 * 选择与给定请求路径最匹配的 OAuth2 Client。
	 * <p>例：{@code fetcher.resolveClient("orders", service, "/reports/daily")}。
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 * @param requestPath 用于 Client 匹配的路径，不含服务 {@code base-url} 的基础目录
	 * @return 选中的 Client
	 */
	public FeignAuthProperties.Client resolveClient(String serviceName, FeignAuthProperties.Service service,
			String requestPath) {
		return this.clientMatcher.match(serviceName, service, requestPath);
	}

	/** 按逻辑名称查找服务；找不到时立即报告配置错误。 */
	private FeignAuthProperties.Service getRequiredService(String serviceName) {
		Map<String, FeignAuthProperties.Service> services = this.properties.getServices();
		FeignAuthProperties.Service service = services == null ? null : services.get(serviceName);
		if (service == null) {
			throw new FeignAuthConfigurationException("Service config not found: " + serviceName);
		}
		return service;
	}

	/** 在进入锁前后各检查一次缓存，只在两次都未命中时取号并写回。 */
	private String getCachedOrFetch(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Client client) {
		String cacheKey = buildCacheKey(serviceName, client);
		OAuth2AccessToken cached = getCachedToken(serviceName, client, cacheKey);

		if (cached != null && StringUtils.isNotBlank(cached.getAccessToken())) {

			return cached.getAccessToken();
		}
		return lockProvider.execute(
				cacheKey,
				() -> {
					OAuth2AccessToken cachedAgain = getCachedToken(serviceName, client, cacheKey);
					if (cachedAgain != null && StringUtils.isNotBlank(cachedAgain.getAccessToken())) {
						return cachedAgain.getAccessToken();
					}
					OAuth2AccessToken refreshed = tokenRequestClient.requestToken(serviceName, service, client);
					putCachedToken(serviceName, client, cacheKey, refreshed);
					if (log.isInfoEnabled()) {
						log.info("FeignAuth [oauth2] fetching new token for service='{}', clientId='{}'",
								serviceName, client.getId());
					}
					return refreshed.getAccessToken();
				});
	}

	/** 生成取号、缓存驱逐和加锁共用的逻辑键，Redis 前缀由相应实现添加。 */
	private static String buildCacheKey(String serviceName, FeignAuthProperties.Client client) {
		return serviceName + ":" + Objects.toString(client.getId(), "");
	}

}
