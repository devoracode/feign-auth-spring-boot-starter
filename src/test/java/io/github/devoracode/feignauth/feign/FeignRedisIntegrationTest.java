package io.github.devoracode.feignauth.feign;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import feign.Feign;
import feign.Request;
import feign.RequestInterceptor;
import feign.RequestLine;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.oauth2.OAuth2ClientMatcher;
import io.github.devoracode.feignauth.oauth2.OAuth2TokenRequestClient;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.lock.RedisCommandLockProvider;
import io.github.devoracode.feignauth.oauth2.lock.RedisLockProvider;
import io.github.devoracode.feignauth.oauth2.store.RedisCommandTokenStore;
import io.github.devoracode.feignauth.oauth2.store.RedisTokenStore;
import io.github.devoracode.feignauth.oauth2.store.SharedEvictionTokenStore.EvictionResult;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfSystemProperty(named = FeignRedisIntegrationTest.REDIS_PORT_PROPERTY, matches = ".+")
class FeignRedisIntegrationTest {

	static final String REDIS_PORT_PROPERTY = "feign-auth.test.redis-port";

	private static final String AUTH_PROPERTY_PREFIX = "feign-auth.services.catalog.auth.";
	private static final String ORDERS_CACHE_KEY = "catalog:orders";
	private static final String FALLBACK_CACHE_KEY = "catalog:default";
	private static final String ORDERS_PATH = "/api/v1/orders";
	private static final String STALE_TOKEN = "stale-token";
	private static final String FRESH_TOKEN = "fresh-token";
	private static final String FALLBACK_TOKEN = "fallback-token";

	@Test
	void refreshesOnlyTheRoutedTokenThroughFeignAndRedis() throws IOException {
		verifyFeignRefresh("lua");
	}

	@Test
	void commandsModeRefreshesTokenAndCleansCacheThroughFeignAndRedis() throws IOException {
		verifyFeignRefresh("commands");
	}

	private void verifyFeignRefresh(String redisMode) throws IOException {
		int redisPort = Integer.parseInt(System.getProperty(REDIS_PORT_PROPERTY));
		String redisPrefix = "feign-auth-it:" + UUID.randomUUID() + ":";
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		try {
			String origin = "http://127.0.0.1:" + server.getAddress().getPort();
			String baseUrl = origin + "/api/v1";
			new ApplicationContextRunner()
					.withUserConfiguration(TestApplication.class, FeignClientConfig.class)
					.withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory(
							new RedisStandaloneConfiguration("127.0.0.1", redisPort),
							LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(5)).build()))
					.withPropertyValues(
							"feign-auth.cache.provider=redis",
							"feign-auth.cache.redis.mode=" + redisMode,
							"feign-auth.cache.redis.key-prefix=" + redisPrefix,
							"feign-auth.http.socket-timeout=5s",
							"feign-auth.services.catalog.base-url=" + baseUrl,
							AUTH_PROPERTY_PREFIX + "type=oauth2",
							AUTH_PROPERTY_PREFIX + "token-url=" + origin + "/token",
							AUTH_PROPERTY_PREFIX + "token-header=Authorization",
							AUTH_PROPERTY_PREFIX + "client-authentication=basic",
							AUTH_PROPERTY_PREFIX + "clients[0].id=orders",
							AUTH_PROPERTY_PREFIX + "clients[0].secret=orders-secret",
							AUTH_PROPERTY_PREFIX + "clients[0].path-prefixes[0]=/orders",
							AUTH_PROPERTY_PREFIX + "clients[1].id=default",
							AUTH_PROPERTY_PREFIX + "clients[1].secret=default-secret")
					.run(context -> assertTokenRefresh(context, server, baseUrl, redisPrefix));
		}
		finally {
			server.stop(0);
		}
	}

	private static void assertTokenRefresh(AssertableApplicationContext context, HttpServer server, String baseUrl,
			String redisPrefix) {
		assertThat(context).hasNotFailed();
		TokenStore store = context.getBean(TokenStore.class);
		StringRedisTemplate redis = context.getBean(StringRedisTemplate.class);
		String ordersTokenKey = redisPrefix + "token:" + ORDERS_CACHE_KEY;
		String fallbackTokenKey = redisPrefix + "token:" + FALLBACK_CACHE_KEY;
		String ordersLockKey = redisPrefix + "lock:" + ORDERS_CACHE_KEY;
		List<String> businessRequests = new CopyOnWriteArrayList<>();
		List<String> tokenRequests = new CopyOnWriteArrayList<>();
		AtomicBoolean lockObserved = new AtomicBoolean();

		server.createContext(ORDERS_PATH, exchange -> {
			businessRequests.add(describeRequest(exchange));
			boolean accepted = FRESH_TOKEN.equals(exchange.getRequestHeaders().getFirst("Authorization"));
			respond(exchange, accepted ? 200 : 401, accepted ? "ok" : "expired token");
		});
		server.createContext("/token", exchange -> {
			tokenRequests.add(describeRequest(exchange));
			lockObserved.set(Boolean.TRUE.equals(redis.hasKey(ordersLockKey)));
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			respond(exchange, 200, "{\"access_token\":\"" + FRESH_TOKEN + "\",\"expires_in\":600}");
		});
		server.start();

		try {
			seedToken(store, ORDERS_CACHE_KEY, STALE_TOKEN);
			seedToken(store, FALLBACK_CACHE_KEY, FALLBACK_TOKEN);
			Orders orders = Feign.builder()
					.options(new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, false))
					.requestInterceptor(context.getBean(RequestInterceptor.class))
					.errorDecoder(context.getBean(ErrorDecoder.class))
					.retryer(context.getBean(Retryer.class))
					.target(Orders.class, baseUrl);

			assertThat(orders.list()).isEqualTo("ok");
			assertThat(businessRequests).containsExactly(
					"GET " + ORDERS_PATH + " [" + STALE_TOKEN + "]",
					"GET " + ORDERS_PATH + " [" + FRESH_TOKEN + "]");
			String encodedCredentials = Base64.getEncoder()
					.encodeToString("orders:orders-secret".getBytes(StandardCharsets.UTF_8));
			assertThat(tokenRequests).containsExactly("POST /token [Basic " + encodedCredentials + "]");
			assertThat(lockObserved.get()).as("Redis lock held during token fetch").isTrue();
			assertThat(redis.hasKey(ordersLockKey)).as("Redis lock released after token fetch").isFalse();
			assertThat(store.get(ORDERS_CACHE_KEY)).extracting(OAuth2AccessToken::getAccessToken).isEqualTo(FRESH_TOKEN);
			assertThat(store.get(FALLBACK_CACHE_KEY)).extracting(OAuth2AccessToken::getAccessToken).isEqualTo(FALLBACK_TOKEN);
			assertThat(redis.getExpire(ordersTokenKey, TimeUnit.SECONDS)).isBetween(480L, 540L);
			if (context.getBean(FeignAuthProperties.class).getCache().getRedis().usesCommands()) {
				assertThat(context.getBean(LockProvider.class)).isExactlyInstanceOf(RedisCommandLockProvider.class);
				assertThat(store).isExactlyInstanceOf(RedisCommandTokenStore.class);
				RedisCommandTokenStore commandStore = (RedisCommandTokenStore) store;
				assertThat(commandStore.evict(ORDERS_CACHE_KEY, FRESH_TOKEN, 30_000L))
						.isEqualTo(EvictionResult.SUPPRESSED);
				redis.opsForValue().set(ordersLockKey, "test-owner", 30, TimeUnit.SECONDS);
				assertThat(store.putIfOwner(ORDERS_CACHE_KEY, token("other-token"), ordersLockKey, "test-owner"))
						.isFalse();
				assertThat(store.remove(ORDERS_CACHE_KEY, "other-token")).isFalse();
				assertThat(store.remove(ORDERS_CACHE_KEY, FRESH_TOKEN)).isTrue();
				redis.opsForValue().set(ordersTokenKey, "not json", 30, TimeUnit.SECONDS);
				assertThat(store.get(ORDERS_CACHE_KEY)).isNull();
				assertThat(redis.hasKey(ordersTokenKey)).isFalse();
			}
		}
		finally {
			redis.delete(Arrays.asList(ordersTokenKey, fallbackTokenKey, ordersLockKey,
					redisPrefix + "lock:" + FALLBACK_CACHE_KEY, cooldownKey(redisPrefix, ORDERS_CACHE_KEY)));
		}
	}

	@Test
	void cleanupScriptRunsOnRealRedis() {
		int redisPort = Integer.parseInt(System.getProperty(REDIS_PORT_PROPERTY));
		LettuceConnectionFactory factory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("127.0.0.1", redisPort));
		factory.afterPropertiesSet();
		try {
			StringRedisTemplate redis = new StringRedisTemplate(factory);
			String prefix = "feign-auth-it:" + UUID.randomUUID() + ":";
			FeignAuthProperties.Redis config = new FeignAuthProperties.Redis();
			config.setKeyPrefix(prefix);
			RedisTokenStore store = new RedisTokenStore(redis, config);
			String tokenKey = prefix + "token:svc:client";
			try {
				// expireAt 已过期而 Redis TTL 仍很长：读取路径必须走「比对后删除」的 Lua 清理，
				// 真实 Redis 上验证脚本可执行、参数序列化正确、匹配时确实删键
				redis.opsForValue().set(tokenKey, "{\"accessToken\":\"t\",\"ttl\":300,\"expireAt\":1}",
						300, TimeUnit.SECONDS);

				assertThat(store.get("svc:client")).isNull();
				assertThat(redis.hasKey(tokenKey)).isFalse();

				// 无法反序列化的坏值走同一条脚本：同样只在键仍是刚读到的值时删除
				redis.opsForValue().set(tokenKey, "not json", 300, TimeUnit.SECONDS);

				assertThat(store.get("svc:client")).isNull();
				assertThat(redis.hasKey(tokenKey)).isFalse();
			}
			finally {
				redis.delete(tokenKey);
			}
		}
		finally {
			factory.destroy();
		}
	}

	@Test
	void conditionalRemoveComparesTheStoredTokenOnRealRedis() {
		int redisPort = Integer.parseInt(System.getProperty(REDIS_PORT_PROPERTY));
		LettuceConnectionFactory factory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("127.0.0.1", redisPort));
		factory.afterPropertiesSet();
		try {
			StringRedisTemplate redis = new StringRedisTemplate(factory);
			String prefix = "feign-auth-it:" + UUID.randomUUID() + ":";
			FeignAuthProperties.Redis config = new FeignAuthProperties.Redis();
			config.setKeyPrefix(prefix);
			RedisTokenStore store = new RedisTokenStore(redis, config);
			String tokenKey = prefix + "token:svc:client";
			try {
				// 缓存里已是 new-token：迟到 401 携带的 old-token 不得删掉它
				redis.opsForValue().set(tokenKey, "{\"accessToken\":\"new-token\",\"ttl\":300,\"expireAt\":4102444800000}",
						300, TimeUnit.SECONDS);
				assertThat(store.remove("svc:client", "old-token")).isFalse();
				assertThat(redis.hasKey(tokenKey)).isTrue();

				// 携带的正是缓存里的令牌：比对命中，删除
				assertThat(store.remove("svc:client", "new-token")).isTrue();
				assertThat(redis.hasKey(tokenKey)).isFalse();

				// 早期带 @class 的条目：脚本用 cjson 解码，类型元数据不影响按 accessToken 比对
				redis.opsForValue().set(tokenKey,
						"{\"@class\":\"io.github.devoracode.feignauth.oauth2.OAuth2AccessToken\","
								+ "\"accessToken\":\"legacy-token\",\"ttl\":300,\"expireAt\":4102444800000}",
						300, TimeUnit.SECONDS);
				assertThat(store.remove("svc:client", "other-token")).isFalse();
				assertThat(redis.hasKey(tokenKey)).isTrue();
				assertThat(store.remove("svc:client", "legacy-token")).isTrue();
				assertThat(redis.hasKey(tokenKey)).isFalse();
			}
			finally {
				redis.delete(tokenKey);
			}
		}
		finally {
			factory.destroy();
		}
	}

	@Test
	void twoStoresShareEvictionCooldownOnRealRedis() {
		int redisPort = Integer.parseInt(System.getProperty(REDIS_PORT_PROPERTY));
		LettuceConnectionFactory factory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("127.0.0.1", redisPort));
		factory.afterPropertiesSet();
		try {
			StringRedisTemplate redis = new StringRedisTemplate(factory);
			String prefix = "feign-auth-it:" + UUID.randomUUID() + ":";
			FeignAuthProperties.Redis config = new FeignAuthProperties.Redis();
			config.setKeyPrefix(prefix);
			RedisTokenStore first = new RedisTokenStore(redis, config);
			RedisTokenStore second = new RedisTokenStore(factory, config);
			String cacheKey = "svc:client";
			String tokenKey = prefix + "token:" + cacheKey;
			String cooldownKey = cooldownKey(prefix, cacheKey);
			try {
				assertThat(first.evict(cacheKey, "old-token", 30_000L)).isEqualTo(EvictionResult.NOT_REMOVED);
				seedToken(first, cacheKey, "first-token");
				assertThat(second.evict(cacheKey, "old-token", 30_000L)).isEqualTo(EvictionResult.NOT_REMOVED);
				assertThat(redis.hasKey(cooldownKey)).isFalse();

				assertThat(first.evict(cacheKey, "first-token", 30_000L)).isEqualTo(EvictionResult.EVICTED);
				assertThat(redis.getExpire(cooldownKey, TimeUnit.MILLISECONDS)).isBetween(1L, 30_000L);
				seedToken(second, cacheKey, "new-token");
				assertThat(second.evict(cacheKey, "new-token", 30_000L)).isEqualTo(EvictionResult.SUPPRESSED);
				assertThat(first.get(cacheKey).getAccessToken()).isEqualTo("new-token");

				redis.expire(cooldownKey, 0, TimeUnit.MILLISECONDS);
				assertThat(second.evict(cacheKey, "new-token", 30_000L)).isEqualTo(EvictionResult.EVICTED);
			}
			finally {
				redis.delete(Arrays.asList(tokenKey, cooldownKey));
			}
		}
		finally {
			factory.destroy();
		}
	}

	private static String cooldownKey(String prefix, String cacheKey) {
		return prefix + "eviction-cooldown:{" + prefix + "token:" + cacheKey + "}:" + cacheKey;
	}

	@Test
	void expiredLeaseCannotPublishAfterAnotherInstanceRefreshes() {
		int redisPort = Integer.parseInt(System.getProperty(REDIS_PORT_PROPERTY));
		LettuceConnectionFactory factory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("127.0.0.1", redisPort));
		factory.afterPropertiesSet();
		StringRedisTemplate redis = new StringRedisTemplate(factory);
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Redis config = properties.getCache().getRedis();
		config.setKeyPrefix("feign-auth-it:" + UUID.randomUUID() + ":");
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		FeignAuthProperties.Client client = new FeignAuthProperties.Client();
		client.setId("client");
		service.getAuth().setType("oauth2");
		service.getAuth().setClients(Collections.singletonList(client));
		properties.getServices().put("svc", service);
		RedisTokenStore store = new RedisTokenStore(redis, config);
		OAuth2TokenRequestClient slowClient = mock(OAuth2TokenRequestClient.class);
		OAuth2TokenRequestClient fastClient = mock(OAuth2TokenRequestClient.class);
		TokenFetcher slow = new TokenFetcher(properties, new OAuth2ClientMatcher(), slowClient, store,
				new RedisLockProvider(redis, config));
		TokenFetcher fast = new TokenFetcher(properties, new OAuth2ClientMatcher(), fastClient, store,
				new RedisLockProvider(redis, config));
		String cacheKey = "svc:client";
		String lockKey = config.getKeyPrefix() + "lock:" + cacheKey;
		try {
			when(fastClient.requestToken("svc", service, client)).thenReturn(token("new-token"));
			when(slowClient.requestToken("svc", service, client)).thenAnswer(invocation -> {
				assertThat(redis.expire(lockKey, 0, TimeUnit.MILLISECONDS)).isTrue();
				assertThat(fast.getToken("svc", "/")).isEqualTo("new-token");
				return token("late-token");
			}).thenAnswer(invocation -> {
				assertThat(redis.expire(lockKey, 0, TimeUnit.MILLISECONDS)).isTrue();
				return token("late-token");
			});

			assertThat(slow.getToken("svc", "/")).isEqualTo("new-token");
			assertThat(store.get(cacheKey).getAccessToken()).isEqualTo("new-token");

			store.remove(cacheKey);
			assertThatThrownBy(() -> slow.getToken("svc", "/")).isInstanceOf(FeignAuthTokenException.class)
					.hasMessageContaining("Token refresh lease expired");
			assertThat(store.get(cacheKey)).isNull();
		}
		finally {
			try {
				store.remove(cacheKey);
				redis.delete(lockKey);
			}
			finally {
				factory.destroy();
			}
		}
	}

	private static void seedToken(TokenStore store, String cacheKey, String value) {
		store.put(cacheKey, token(value));
	}

	private static OAuth2AccessToken token(String value) {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken(value);
		token.setTtl(300L);
		token.setExpireAt(System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(300));
		return token;
	}

	private static String describeRequest(HttpExchange exchange) {
		return exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
				+ exchange.getRequestHeaders().get("Authorization");
	}

	private static void respond(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		try {
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
		}
		finally {
			exchange.close();
		}
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	static class TestApplication {
	}

	interface Orders {

		@RequestLine("GET /orders")
		String list();

	}

}
