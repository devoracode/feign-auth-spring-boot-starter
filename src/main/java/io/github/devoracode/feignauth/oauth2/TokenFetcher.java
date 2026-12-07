package io.github.devoracode.feignauth.oauth2;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.store.SharedEvictionTokenStore;
import io.github.devoracode.feignauth.oauth2.store.SharedEvictionTokenStore.EvictionResult;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.Assert;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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

	private final Map<String, Long> lastEvictionNanos = new ConcurrentHashMap<>();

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
	 * 令牌驱逐的结果，供状态处理器决定是否重放请求。
	 */
	public enum EvictionOutcome {

		/** 驱逐了请求实际使用的令牌，缓存已被清空。 */
		EVICTED,

		/** 缓存里已是别的令牌（别的线程已刷新），没有删除任何东西；状态处理器仍会重放一次。 */
		REFRESHED_ELSEWHERE,

		/** 未尝试删除：处于驱逐冷却期，或该服务本来就不是 OAuth2。 */
		SUPPRESSED,

		/** 冷却期外尝试删除，但缓存里已没有对应令牌。 */
		ABSENT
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
		return invalidateToken(serviceName, requestPath, null) == EvictionOutcome.EVICTED;
	}

	/**
	 * 使按给定请求路径选定的已缓存 OAuth2 访问令牌失效，并区分「已驱逐」与「别的线程已刷新」。
	 * <p>传入请求实际使用的令牌时，只有缓存里仍是它才会删除：迟到的 401 不会误删
	 * 并发刷新写入的新令牌。传入 {@code null} 时退化为无条件删除。
	 * <p>例：{@code EvictionOutcome outcome = fetcher.invalidateToken("orders", "/orders/42", usedToken)}。
	 * @param serviceName 逻辑服务名
	 * @param requestPath 与取令牌时相同的 Client 匹配路径，不含服务 {@code base-url} 的基础目录
	 * @param usedAccessToken 请求实际使用的令牌；{@code null} 表示无从比较
	 * @return 驱逐结果
	 * @throws FeignAuthConfigurationException 服务不存在或客户端路由配置非法
	 * @throws FeignAuthTokenException 缓存驱逐失败
	 */
	public EvictionOutcome invalidateToken(String serviceName, String requestPath, String usedAccessToken) {
		FeignAuthProperties.Service service = getRequiredService(serviceName);
		FeignAuthProperties.Auth auth = service.getAuth();
		if (auth == null || !auth.isOAuth2()) {
			return EvictionOutcome.SUPPRESSED;
		}

		FeignAuthProperties.Client client = resolveClient(serviceName, service, requestPath);
		String cacheKey = buildCacheKey(serviceName, client);
		EvictionResult result = evictCachedToken(serviceName, client, cacheKey, usedAccessToken);
		if (result == EvictionResult.SUPPRESSED) {
			if (log.isWarnEnabled()) {
				log.warn("FeignAuth [oauth2] eviction suppressed by cooldown: service='{}', clientId='{}'",
						serviceName, client.getId());
			}
			return EvictionOutcome.SUPPRESSED;
		}
		if (result == EvictionResult.NOT_REMOVED) {
			// 没删掉：要么缓存里已换成别的令牌（并发刷新），要么本来就空（已按 TTL 过期）
			return holdsAnotherToken(serviceName, client, cacheKey, usedAccessToken)
					? EvictionOutcome.REFRESHED_ELSEWHERE : EvictionOutcome.ABSENT;
		}
		if (log.isInfoEnabled()) {
			log.info("FeignAuth [oauth2] token evicted for service='{}', clientId='{}'",
					serviceName, client.getId());
		}
		return EvictionOutcome.EVICTED;
	}

	/**
	 * 按值驱逐未命中后回读一次，判断缓存里是否已是另一个非空令牌。
	 * <p>只有驱逐未命中才会走这里，命中路径不会多读；Redis 场景这一步是额外的 {@code GET} 往返。
	 */
	private boolean holdsAnotherToken(String serviceName, FeignAuthProperties.Client client, String cacheKey,
			String usedAccessToken) {
		if (usedAccessToken == null) {
			return false;
		}
		OAuth2AccessToken current = getCachedToken(serviceName, client, cacheKey);
		return current != null && StringUtils.isNotBlank(current.getAccessToken())
				&& !usedAccessToken.equals(current.getAccessToken());
	}

	/**
	 * 驱逐缓存令牌，并把存储层故障收敛为 {@link FeignAuthTokenException}。
	 *
	 * <p>Redis 连接失败、序列化异常等都是 spring-data 的 RuntimeException，此前会原样穿过
	 * {@code FeignAuthStatusHandler} 交给业务方：调用方看到的是与鉴权无关的异常类型，
	 * 无法用 starter 声明的异常做统一降级。cause 一律保留，真实原因仍可读出。
	 */
	private EvictionResult evictCachedToken(String serviceName, FeignAuthProperties.Client client, String cacheKey,
			String usedAccessToken) {
		try {
			if (this.tokenStore instanceof SharedEvictionTokenStore) {
				return Objects.requireNonNull(((SharedEvictionTokenStore) this.tokenStore).evict(
						cacheKey, usedAccessToken, EVICT_COOLDOWN_MILLIS), "Missing shared token eviction result");
			}
			return evictLocally(cacheKey, usedAccessToken);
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

	private EvictionResult evictLocally(String cacheKey, String usedAccessToken) {
		AtomicReference<EvictionResult> result = new AtomicReference<>(EvictionResult.NOT_REMOVED);
		this.lastEvictionNanos.compute(cacheKey, (key, lastEviction) -> {
			if (lastEviction != null && System.nanoTime() - lastEviction
					< TimeUnit.MILLISECONDS.toNanos(EVICT_COOLDOWN_MILLIS)) {
				result.set(EvictionResult.SUPPRESSED);
				return lastEviction;
			}
			boolean removed = usedAccessToken == null ? this.tokenStore.remove(key)
					: this.tokenStore.remove(key, usedAccessToken);
			if (removed) {
				result.set(EvictionResult.EVICTED);
				return System.nanoTime();
			}
			return null;
		});
		return result.get();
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
	private boolean putCachedToken(String serviceName, FeignAuthProperties.Client client, String cacheKey,
			OAuth2AccessToken token, String lockKey, String owner) {
		try {
			if (owner != null) {
				return this.tokenStore.putIfOwner(cacheKey, token, lockKey, owner);
			}
			this.tokenStore.put(cacheKey, token);
			return true;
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
		return lockProvider.executeWithOwner(
				cacheKey,
				(lockKey, owner) -> {
					OAuth2AccessToken cachedAgain = getCachedToken(serviceName, client, cacheKey);
					if (cachedAgain != null && StringUtils.isNotBlank(cachedAgain.getAccessToken())) {
						return cachedAgain.getAccessToken();
					}
					OAuth2AccessToken refreshed = tokenRequestClient.requestToken(serviceName, service, client);
					if (!putCachedToken(serviceName, client, cacheKey, refreshed, lockKey, owner)) {
						OAuth2AccessToken winner = getCachedToken(serviceName, client, cacheKey);
						if (winner != null && StringUtils.isNotBlank(winner.getAccessToken())) {
							return winner.getAccessToken();
						}
						throw new FeignAuthTokenException("Token refresh lease expired for key: " + cacheKey);
					}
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
