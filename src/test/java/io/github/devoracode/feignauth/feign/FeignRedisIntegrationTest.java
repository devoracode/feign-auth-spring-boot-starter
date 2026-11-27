package io.github.devoracode.feignauth.feign;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import feign.Feign;
import feign.Request;
import feign.RequestInterceptor;
import feign.RequestLine;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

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
		}
		finally {
			redis.delete(Arrays.asList(ordersTokenKey, fallbackTokenKey, ordersLockKey,
					redisPrefix + "lock:" + FALLBACK_CACHE_KEY));
		}
	}

	private static void seedToken(TokenStore store, String cacheKey, String value) {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken(value);
		token.setTtl(300L);
		token.setExpireAt(System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(300));
		store.put(cacheKey, token);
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
