package io.github.devoracode.feignauth.feign;

import ch.qos.logback.classic.Level;
import feign.Request;
import feign.RequestTemplate;
import feign.Response;
import feign.RetryableException;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.*;
import io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider;
import io.github.devoracode.feignauth.oauth2.store.LocalTokenStore;
import lombok.AccessLevel;
import lombok.Getter;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class FeignAuthErrorDecoderTest {

	@Test
	void evictsOAuth2TokenAndRetriesWhenRemoteServiceReturns423() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-1");

		Exception exception = decoder.decode("MeasureClient#getReading",
				response(423, "https://api.service-a.com/api/measure/read/1", "token-1"));

		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");
		assertThat(tokenRequestClient.getRequestCount()).isEqualTo(2);
	}

	@Test
	void evictsOAuth2TokenAndRetriesWhenRemoteServiceReturns401() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-1");

		Exception exception = decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api/measure/read/1", "token-1"));

		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");
		assertThat(tokenRequestClient.getRequestCount()).isEqualTo(2);
	}

	@Test
	void evictsTokenWhenFinalUrlContainsRepeatedSlashes() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-1");

		Exception exception = decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api//measure/read/1", "token-1"));

		// 修复前这条 URL 匹配不到 telemetry，会落到 default client 的缓存键上空转
		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");
		assertThat(tokenRequestClient.getRequestCount()).isEqualTo(2);
	}

	@Test
	void unparsableRequestUrlFallsBackToPlainErrorInsteadOfThrowing() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		Exception exception = decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api/measure/read/1 2"));

		// 修复前这里抛的是 URI.create 的 IllegalArgumentException
		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(exception instanceof RetryableException).isFalse();
	}

	@Test
	void unparsableRequestUrlWarnsOnEveryAttempt() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		LogCaptures warnings = LogCaptures.attach(FeignAuthStatusHandler.class);
		try {
			decoder.decode("MeasureClient#getReading", response(401, "https://api.service-a.com/api/bad url/1"));
			decoder.decode("MeasureClient#getReading", response(401, "https://api.service-a.com/api/bad url/1"));
		} finally {
			warnings.detach();
		}

		// 无法解析的 URL 不再按 URL 去重：每个到达的响应都记一条 WARN，也不降级为 DEBUG
		assertThat(warnings.count(Level.WARN)).isEqualTo(2);
		assertThat(warnings.count(Level.DEBUG)).isZero();
		assertThat(warnings.contains(Level.WARN, "cannot parse request url")).isTrue();
		assertThat(warnings.contains(Level.WARN, "warned once")).isFalse();
	}

	@Test
	void repeatedExpiredTokenWithinCooldownPropagatesOriginalErrorWithoutRetry() throws Exception {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-1");
		// 首次 401：清缓存并重试
		assertThat(decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api/measure/read/1", "token-1")))
				.isInstanceOf(RetryableException.class);
		// 重试路径拉取新 token 并缓存
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");

		// 冷却期内再次 401：淘汰被抑制，传播原始错误且不触发重试
		Exception second = decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api/measure/read/1", "token-2"));
		assertThat(second).isInstanceOf(FeignAuthTokenException.class);
		assertThat(second instanceof RetryableException).isFalse();
		// token-2 仍在缓存，未再拉取新令牌
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");
		assertThat(tokenRequestClient.getRequestCount()).isEqualTo(2);
	}

	@Test
	void evictionAllowedAgainAfterCooldownWindowElapsed() throws Exception {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		properties.getServices().put("measure", oauth2Service("https://api.service-a.com",
				client("telemetry", "/api/measure"), client("default")));

		CountingTokenRequestClient tokenRequestClient = new CountingTokenRequestClient();
		TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenRequestClient,
				new LocalTokenStore(), new LocalLockProvider());
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);

		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-1");
		seedLastEvictionNanos(tokenFetcher, "measure:telemetry", System.nanoTime() - TimeUnit.SECONDS.toNanos(60));

		assertThat(decoder.decode("MeasureClient#getReading",
				response(401, "https://api.service-a.com/api/measure/read/1", "token-1")))
				.isInstanceOf(RetryableException.class);
		assertThat(tokenFetcher.getToken("measure", "/api/measure/read/1")).isEqualTo("token-2");
		assertThat(tokenRequestClient.getRequestCount()).isEqualTo(2);
	}

	// 冷却窗口硬编码 30 秒、无时钟注入口，本用例要的是「冷却已过」这一半（「冷却期内不驱逐」已由
	// TokenFetcherTest 走公开 API 覆盖），只能反射把时间戳设成 60 秒前；改名时当场抛 NoSuchFieldException
	@SuppressWarnings("unchecked")
	private static void seedLastEvictionNanos(TokenFetcher fetcher, String cacheKey, long nanos) throws Exception {
		Field field = TokenFetcher.class.getDeclaredField("lastEvictionNanos");
		field.setAccessible(true);
		((Map<String, Long>) field.get(fetcher)).put(cacheKey, nanos);
	}

	private static Response response(int status, String url) {
		return response(status, url, null);
	}

	private static Response response(int status, String url, String usedToken) {
		Map<String, Collection<String>> headers = usedToken == null ? Collections.emptyMap()
				: Collections.singletonMap("x-token", Collections.singletonList(usedToken));
		Request request = Request.create(Request.HttpMethod.GET, url,
				headers,
				null, StandardCharsets.UTF_8, new RequestTemplate());
		return Response.builder()
				.status(status)
				.reason("test")
				.request(request)
				.headers(Collections.<String, Collection<String>>emptyMap())
				.build();
	}

	private static FeignAuthProperties.Service oauth2Service(String baseUrl, FeignAuthProperties.Client... clients) {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(baseUrl);

		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType("oauth2");
		auth.setTokenUrl(baseUrl + "/oauth/token");
		auth.setClients(Arrays.asList(clients));
		service.setAuth(auth);
		return service;
	}

	private static FeignAuthProperties.Client client(String id, String... pathPrefixes) {
		FeignAuthProperties.Client client = new FeignAuthProperties.Client();
		client.setId(id);
		client.setSecret("secret-" + id);
		client.setPathPrefixes(Arrays.asList(pathPrefixes));
		return client;
	}

	private static final class CountingTokenRequestClient extends OAuth2TokenRequestClient {

		@Getter(AccessLevel.PRIVATE)
		private int requestCount;

		private CountingTokenRequestClient() {
			super(new OAuth2TokenResponseParser(), new HeaderManager(), new FeignAuthProperties.Http());
		}

		@Override
		public OAuth2AccessToken requestToken(String serviceName, FeignAuthProperties.Service service,
				FeignAuthProperties.Client client) {
			this.requestCount++;
			OAuth2AccessToken accessToken = new OAuth2AccessToken();
			accessToken.setAccessToken("token-" + this.requestCount);
			accessToken.setExpireAt(System.currentTimeMillis() + 60_000L);
			return accessToken;
		}

	}

}
