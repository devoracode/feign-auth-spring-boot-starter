package io.github.devoracode.feignauth.feign;

import ch.qos.logback.classic.Level;
import feign.Feign;
import feign.FeignException;
import feign.Request;
import feign.RequestLine;
import feign.RequestTemplate;
import feign.Response;
import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.github.devoracode.feignauth.feign.FeignAuthStatusHandler.MAX_ERROR_BODY_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 表征测试：固定 {@link FeignAuthStatusHandler} 在各种 HTTP 状态码下产出的异常类型与错误文案。
 * <p>异常文案与错误码属于对外契约，状态码分支改写为表驱动前后必须逐字节一致，
 * 因此先在原实现上跑绿再重构。
 */
class FeignAuthStatusMessageTest {

	private static final String BASE_URL = "https://api.service-b.com";

	private static final String MEASURE_PATH = "/api/measure/read/1";

	private static final String EXPIRED_BODY = "{\"code\":421}";

	@Test
	void everyDocumentedStatusCodeHasItsOwnAdviceForMatchedService() {
		Map<Integer, String> adviceByStatus = new LinkedHashMap<Integer, String>();
		adviceByStatus.put(401, "current credentials are not allowed to access this endpoint");
		adviceByStatus.put(403, "the remote service explicitly rejected this request");
		adviceByStatus.put(404, "the target resource or path does not exist");
		adviceByStatus.put(429, "the remote service rate limit has been exceeded");
		adviceByStatus.put(500, "the remote service is temporarily unavailable");
		adviceByStatus.put(502, "the remote service is temporarily unavailable");
		adviceByStatus.put(503, "the remote service is temporarily unavailable");
		adviceByStatus.put(599, "the remote service is temporarily unavailable");

		for (Map.Entry<Integer, String> entry : adviceByStatus.entrySet()) {
			int status = entry.getKey();
			assertThat(messageOf(handlerWith("orders", apiKeyService("orders", BASE_URL, "/api/orders"))
					.handle("OrderClient#get", response(status, BASE_URL + "/api/orders/1"))))
							.as("status " + status)
							.isEqualTo("FeignAuth: service 'orders' returned " + status + ", " + entry.getValue());
		}
	}

	@Test
	void otherClientErrorsFallBackToGenericRemoteSideAdvice() {
		FeignAuthStatusHandler handler = handlerWith("orders", apiKeyService("orders", BASE_URL, "/api/orders"));

		// 400..499 中未被单独说明的状态码（含 499 这个 5xx 边界前一位）都走通用文案
		for (int status : new int[] { 400, 402, 418, 422, 451, 499 }) {
			assertThat(messageOf(handler.handle("OrderClient#get", response(status, BASE_URL + "/api/orders/1"))))
					.as("status " + status)
					.isEqualTo("FeignAuth: service 'orders' returned " + status + ", request failed on the remote side");
		}
	}

	@Test
	void adviceUsesFeignAuthTokenExceptionWithOriginalFeignCause() {
		Exception exception = handlerWith("orders", apiKeyService("orders", BASE_URL, "/api/orders"))
				.handle("OrderClient#get", response(403, BASE_URL + "/api/orders/1"));

		// 异常类型同样是契约：不能退化成 FeignException，cause 必须保留原始错误状态
		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(feignCause(exception, 403).contentUTF8()).isEmpty();
	}

	@Test
	void unmatchedServiceIsReportedAsUnknownName() {
		FeignAuthStatusHandler handler = handlerWith("orders", apiKeyService("orders", BASE_URL, "/api/orders"));

		assertThat(messageOf(handler.handle("OrderClient#get", response(403, "https://other.example.com/api/orders/1"))))
				.isEqualTo("FeignAuth: service 'unknown' returned 403,"
						+ " the remote service explicitly rejected this request");
	}

	@Test
	void defaultDecoderUsesTheSamePreviewAndFeignClosesTheOriginalBody() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		CountingBody body = paddedBody(EXPIRED_BODY, MAX_ERROR_BODY_BYTES * 2);
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(matcher("measure", service), tokenFetcher);
		MeasureClient client = Feign.builder().retryer(Retryer.NEVER_RETRY).errorDecoder(decoder)
				.client((request, options) -> Response.builder().status(302).request(request)
						.headers(Collections.singletonMap("Retry-After", Collections.singletonList("1")))
						.body(body, null).build())
				.target(MeasureClient.class, BASE_URL);

		Throwable exception = catchThrowable(client::read);

		assertThat(exception).isInstanceOf(RetryableException.class);
		// 这里的 retryAfter 来自响应头 Retry-After: 1（Feign 的 ErrorDecoder.Default 读的），
		// 不是 starter 自己设的——302 属于非 4xx/5xx，starter 交回默认解码器
		assertThat(((RetryableException) exception).retryAfter()).isNotNull();
		assertThat(feignCause(exception, 302).contentUTF8()).startsWith(EXPIRED_BODY).hasSize(MAX_ERROR_BODY_BYTES);
		assertThat(body.bytesRead()).isEqualTo(MAX_ERROR_BODY_BYTES + 1);
		assertThat(body.closed).isTrue();
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void apiKeyServiceNeverTouchesTokenCacheOn401() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		Exception exception = handler("orders", apiKeyService("orders", BASE_URL, "/api/orders"), tokenFetcher)
				.handle("OrderClient#get", response(401, BASE_URL + "/api/orders/1"));

		// 只有 oauth2 服务才驱逐令牌；api-key 服务即使是 401 也只报文案
		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void evictedTokenMessageDoesNotPromiseAReplay() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		CountingBody body = paddedBody("unauthorized", MAX_ERROR_BODY_BYTES * 2);

		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "used-token")
						.toBuilder().body(body, null).build());

		assertThat(exception).isInstanceOf(RetryableException.class);
		// 重放不额外等待：retryAfter 取当前时刻，Retryer 遇到已到点的时刻不会睡。
		// 但它必须保持非 null —— 自定义 Retryer 靠它区分「令牌过期重放」与「传输失败」
		// Feign 13 起 retryAfter() 返回 Long 毫秒值，更早版本返回 Date
		Object retryAfter = ((RetryableException) exception).retryAfter();
		assertThat(retryAfter).isNotNull();
		long retryAfterMillis = retryAfter instanceof Date ? ((Date) retryAfter).getTime() : ((Long) retryAfter);
		assertThat(retryAfterMillis).isLessThanOrEqualTo(System.currentTimeMillis());
		assertThat(messageOf(exception)).isEqualTo("FeignAuth: service 'measure' returned 401, OAuth2 token cache evicted");
		assertThat(body.bytesRead()).isZero();
	}

	@Test
	void suppressedEvictionMessageAnnouncesNoRetry() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.SUPPRESSED);
		CountingBody body = paddedBody("locked", MAX_ERROR_BODY_BYTES * 2);

		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(423, BASE_URL + MEASURE_PATH, "x-token", "used-token")
						.toBuilder().body(body, null).build());

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(exception instanceof RetryableException).isFalse();
		assertThat(messageOf(exception)).isEqualTo("FeignAuth: service 'measure' returned 423,"
				+ " OAuth2 token eviction skipped (cooldown or cache empty), request not retried");
		assertThat(feignCause(exception, 423).contentUTF8()).startsWith("locked").hasSize(MAX_ERROR_BODY_BYTES);
		assertThat(body.bytesRead()).isEqualTo(MAX_ERROR_BODY_BYTES + 1);
	}

	@Test
	void businessStatusFromTheBodyNeverBecomesTheExceptionStatus() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.SUPPRESSED);
		Response response = responseWithToken(200, BASE_URL + MEASURE_PATH, "x-token", "used-token").toBuilder()
				.body(EXPIRED_BODY, StandardCharsets.UTF_8).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		// 业务状态码（421）只出现在消息里：e.status() 必须是 HTTP 状态码，否则使用方按
		// e.status() 分支的逻辑会走错分支，与 cause.status() 也对不上
		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(((FeignAuthTokenException) exception).status()).isEqualTo(200);
		assertThat(feignCause(exception, 200).status()).isEqualTo(200);
		assertThat(messageOf(exception)).contains("421")
				.contains("OAuth2 token eviction skipped (cooldown or cache empty), request not retried");
	}

	@Test
	void businessStatusCodeIsReportedInTheMessageButNotAsTheHttpStatus() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		service.getAuth().getExpiredTokenStatuses().add(10001);
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.SUPPRESSED);
		Response response = response(200, BASE_URL + MEASURE_PATH).toBuilder()
				.body("{\"code\":10001}", StandardCharsets.UTF_8).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(((FeignAuthTokenException) exception).status()).isEqualTo(200);
		assertThat(feignCause(exception, 200).status()).isEqualTo(200);
		assertThat(messageOf(exception)).contains("10001");
	}

	@Test
	void replayableExceptionAlsoCarriesTheHttpStatusNotTheBusinessStatus() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		Response response = responseWithToken(200, BASE_URL + MEASURE_PATH, "x-token", "used-token").toBuilder()
				.body(EXPIRED_BODY, StandardCharsets.UTF_8).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		// 重放路径与上面同口径：业务状态码在消息里，异常本体的状态码是 HTTP 状态码
		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(((RetryableException) exception).status()).isEqualTo(200);
		assertThat(messageOf(exception)).contains("421");
	}

	@Test
	void evictionComparesTheTokenThatWasActuallySent() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), anyString()))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);

		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "used-token"));

		// 驱逐必须携带「这次请求实际发出去的令牌」：迟到 401 才能与已刷新的缓存区分开
		assertThat(exception).isInstanceOf(RetryableException.class);
		verify(tokenFetcher).invalidateToken("measure", MEASURE_PATH, "used-token");
	}

	@Test
	void tokenPrefixIsStrippedBeforeComparison() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setTokenPrefix("Bearer ");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), anyString()))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);

		handler("measure", service, tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "Bearer abc"));

		// 配置了 token-prefix 时缓存里存的是不带前缀的令牌
		verify(tokenFetcher).invalidateToken("measure", MEASURE_PATH, "abc");
	}

	@Test
	void missingAuthHeaderLeavesTheCacheUntouched() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", response(401, BASE_URL + MEASURE_PATH));

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("request token unavailable");
		assertThat(feignCause(exception, 401).status()).isEqualTo(401);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void headerWithMismatchedPrefixIsNotTreatedAsTheToken() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setTokenPrefix("Bearer ");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		Exception exception = handler("measure", service, tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "Basic abc"));

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void multipleAuthHeaderValuesLeaveTheCacheUntouched() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		Request request = Request.create(Request.HttpMethod.GET, BASE_URL + MEASURE_PATH,
				Collections.singletonMap("X-Token", Arrays.asList("first-token", "second-token")),
				null, StandardCharsets.UTF_8, new RequestTemplate());
		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", response(401, request.url()).toBuilder().request(request).build());

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void alreadyRefreshedElsewhereIsRetriedWithoutTouchingTheNewToken() {
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), anyString()))
				.thenReturn(TokenFetcher.EvictionOutcome.REFRESHED_ELSEWHERE);

		Exception exception = handler("measure", oauth2Service("measure", BASE_URL, "/api/measure"), tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "used-token"));

		// 别的线程已刷新：缓存不动，但请求仍值得重放一次（会用上新令牌）
		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(((RetryableException) exception).retryAfter()).isNotNull();
		assertThat(messageOf(exception))
				.isEqualTo("FeignAuth: service 'measure' returned 401, OAuth2 token already refreshed elsewhere");
	}

	@Test
	void blankTokenPrefixIsNotTreatedAsPartOfTheHeader() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setTokenPrefix(" ");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any()))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);

		handler("measure", service, tokenFetcher)
				.handle("MeasureClient#get", responseWithToken(401, BASE_URL + MEASURE_PATH, "x-token", "used-token"));

		// 空白前缀与注入侧同口径：视为没有前缀，整串就是令牌
		verify(tokenFetcher).invalidateToken("measure", MEASURE_PATH, "used-token");
	}

	// ── 远程正文的读取 ──────────────────────────────────────────────────────

	@Test
	void partialBodySurvivesAReadFailureForTheFeignCause() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		LogCaptures logs = LogCaptures.attach(FeignAuthStatusHandler.class);
		try {
			// 正文读了一半连接就断了：这些字节已经在流上消费掉，不回灌就永远丢了
			Response response = response(500, BASE_URL + "/api/measure/read/1",
					bodyStream("{\"code\":421,\"message\":\"boom\"}", 10));

			Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

			assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
			assertThat(feignCause(exception, 500).contentUTF8()).isEqualTo("{\"code\":42");
			assertThat(logs.contains(Level.WARN, "Failed to read response body")).isTrue();
			// 截断的正文不足以判定令牌过期，不能据此清缓存重放
			verifyNoInteractions(tokenFetcher);
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void readFailureAfterTheWholePayloadKeepsItForTheCauseWithoutRetrying() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		Response response = response(500, BASE_URL + "/api/measure/read/1", bodyStream("{\"code\":421}", 12));

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		// 只有完整读完的正文才参与过期判定：读取既然失败了，这条响应就按普通远程错误处理
		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(exception instanceof RetryableException).isFalse();
		assertThat(feignCause(exception, 500).contentUTF8()).isEqualTo(EXPIRED_BODY);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void completeBodyAtTheExactLimitStillDrivesExpiredTokenDetection() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any())).thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		CountingBody body = paddedBody(EXPIRED_BODY, MAX_ERROR_BODY_BYTES);
		Response response = responseWithToken(500, BASE_URL + MEASURE_PATH, "x-token", "used-token")
				.toBuilder().body(body, null).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		assertThat(exception).isInstanceOf(RetryableException.class);
		assertThat(body.bytesRead()).isEqualTo(MAX_ERROR_BODY_BYTES);
		verify(tokenFetcher).invalidateToken("measure", MEASURE_PATH, "used-token");
	}

	@Test
	void nestedTextStatusCanEvictTheToken() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("data.status.code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken("measure", MEASURE_PATH, "used-token"))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		Response response = responseWithToken(500, BASE_URL + MEASURE_PATH, "x-token", "used-token").toBuilder()
				.body("{\"data\":{\"status\":{\"code\":\"421\"}}}", StandardCharsets.UTF_8).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		assertThat(exception).isInstanceOf(RetryableException.class);
		verify(tokenFetcher).invalidateToken("measure", MEASURE_PATH, "used-token");
	}

	@Test
	void fractionalAndOutOfRangeNumericStatusesCannotEvictTheToken() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.invalidateToken(anyString(), anyString(), any()))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		FeignAuthStatusHandler handler = handler("measure", service, tokenFetcher);

		for (String body : Arrays.asList("{\"code\":401.5}", "{\"code\":4294967717}",
				"{\"code\":2147483648}", "{\"code\":-2147483649}")) {
			Response response = responseWithToken(500, BASE_URL + MEASURE_PATH, "x-token", "used-token")
					.toBuilder().body(body, StandardCharsets.UTF_8).build();

			Exception exception = handler.handle("MeasureClient#get", response);

			assertThat(exception).as(body).isInstanceOf(FeignAuthTokenException.class);
			assertThat(exception instanceof RetryableException).as(body).isFalse();
		}
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void oversizedBodyCannotEvictTokenEvenWhenItsPrefixContainsAnExpiredStatus() {
		FeignAuthProperties.Service service = oauth2Service("measure", BASE_URL, "/api/measure");
		service.getAuth().setResponseStatusField("code");
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		CountingBody body = paddedBody(EXPIRED_BODY, MAX_ERROR_BODY_BYTES * 2);
		Response response = response(500, BASE_URL + MEASURE_PATH).toBuilder().body(body, EXPIRED_BODY.length()).build();

		Exception exception = handler("measure", service, tokenFetcher).handle("MeasureClient#get", response);

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(feignCause(exception, 500).contentUTF8()).startsWith(EXPIRED_BODY).hasSize(MAX_ERROR_BODY_BYTES);
		assertThat(body.bytesRead()).isEqualTo(MAX_ERROR_BODY_BYTES + 1);
		verifyNoInteractions(tokenFetcher);
	}

	@Test
	void oversizedBodyIsAlsoBoundedWithoutBusinessStatusChecking() {
		FeignAuthProperties.Service service = apiKeyService("orders", BASE_URL, "/api/orders");
		CountingBody body = paddedBody("unavailable", MAX_ERROR_BODY_BYTES * 2);
		Response response = response(503, BASE_URL + "/api/orders/1", body);

		Exception exception = handlerWith("orders", service).handle("OrderClient#get", response);

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		assertThat(feignCause(exception, 503).contentUTF8()).startsWith("unavailable").hasSize(MAX_ERROR_BODY_BYTES);
		assertThat(body.bytesRead()).isEqualTo(MAX_ERROR_BODY_BYTES + 1);
	}

	// ── 装配与辅助 ────────────────────────────────────────────────────────

	private static FeignAuthStatusHandler handlerWith(String name, FeignAuthProperties.Service service) {
		return handler(name, service, mock(TokenFetcher.class));
	}

	/** 异常文案里的服务名取自配置 map 的键，与 Service 对象本身无关。 */
	private static FeignAuthStatusHandler handler(String name, FeignAuthProperties.Service service,
			TokenFetcher tokenFetcher) {
		return new FeignAuthStatusHandler(matcher(name, service), tokenFetcher);
	}

	private static ServiceMatcher matcher(String name, FeignAuthProperties.Service service) {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<String, FeignAuthProperties.Service>());
		properties.getServices().put(name, service);
		return new ServiceMatcher(properties);
	}

	private static String messageOf(Exception exception) {
		assertThat(exception).isNotNull();
		return exception.getMessage();
	}

	private static FeignException feignCause(Throwable exception, int status) {
		assertThat(exception.getCause()).isInstanceOf(FeignException.class);
		FeignException cause = (FeignException) exception.getCause();
		assertThat(cause.status()).isEqualTo(status);
		return cause;
	}

	private static FeignAuthProperties.Service apiKeyService(String name, String baseUrl, String prefix) {
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType("api-key");
		auth.setValue("sk-" + name);
		auth.setPathPrefixes(Collections.singletonList(prefix));
		return service(baseUrl, auth);
	}

	private static FeignAuthProperties.Service oauth2Service(String name, String baseUrl, String prefix) {
		FeignAuthProperties.Client client = new FeignAuthProperties.Client();
		client.setId(name);
		client.setSecret("secret-" + name);
		client.setPathPrefixes(Collections.singletonList(prefix));

		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType("oauth2");
		auth.setTokenUrl(baseUrl + "/oauth/token");
		auth.setClients(Arrays.asList(client));
		return service(baseUrl, auth);
	}

	private static FeignAuthProperties.Service service(String baseUrl, FeignAuthProperties.Auth auth) {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(baseUrl);
		service.setAuth(auth);
		return service;
	}

	private static Response response(int status, String url) {
		Request request = Request.create(Request.HttpMethod.GET, url,
				Collections.<String, Collection<String>>emptyMap(),
				null, StandardCharsets.UTF_8, new RequestTemplate());
		return Response.builder()
				.status(status)
				.reason("test")
				.request(request)
				.headers(Collections.<String, Collection<String>>emptyMap())
				.build();
	}

	private static Response responseWithToken(int status, String url, String headerName, String headerValue) {
		Request request = Request.create(Request.HttpMethod.GET, url,
				Collections.singletonMap(headerName, Collections.singletonList(headerValue)),
				null, StandardCharsets.UTF_8, new RequestTemplate());
		return Response.builder()
				.status(status)
				.reason("test")
				.request(request)
				.headers(Collections.<String, Collection<String>>emptyMap())
				.build();
	}

	private static Response response(int status, String url, InputStream body) {
		return response(status, url).toBuilder().body(body, null).build();
	}

	private static CountingBody paddedBody(String prefix, int length) {
		byte[] body = Arrays.copyOf(prefix.getBytes(StandardCharsets.UTF_8), length);
		Arrays.fill(body, prefix.length(), length, (byte) ' ');
		return new CountingBody(body);
	}

	/** failAt 为负数表示正常读完；否则交付 failAt 个字节后即抛 IOException，模拟连接中途断开。 */
	private static InputStream bodyStream(String content, final int failAt) {
		final byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		return new InputStream() {

			private int index;

			@Override
			public int read() throws IOException {
				if (failAt >= 0 && this.index == failAt) {
					throw new IOException("connection reset while reading the response body");
				}
				if (this.index >= bytes.length) {
					return -1;
				}
				return bytes[this.index++] & 0xff;
			}

		};
	}

	interface MeasureClient {

		@RequestLine("GET " + MEASURE_PATH)
		String read();

	}

	private static final class CountingBody extends ByteArrayInputStream {

		private boolean closed;

		private CountingBody(byte[] bytes) {
			super(bytes);
		}

		private int bytesRead() {
			return this.pos;
		}

		@Override
		public void close() {
			this.closed = true;
		}

	}

}
