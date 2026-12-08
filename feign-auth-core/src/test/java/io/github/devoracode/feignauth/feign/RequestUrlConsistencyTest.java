package io.github.devoracode.feignauth.feign;

import feign.Request;
import feign.RequestTemplate;
import feign.Target;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 验证请求拦截器和错误处理器对同一个 URL 的拆解口径。
 *
 * <p>请求拦截器优先使用模板中的绝对地址，只有相对路径才用声明的 target 补全。
 * 两者必须得到完全相同的 {@code (baseUrl, requestPath)}，否则 4xx 时可能找不到待驱逐的令牌。
 *
 * <p>这里刻意不配置任何服务并关闭 {@code fail-on-no-match}：断言的是拆解结果本身，
 * 匹配与驱逐行为由 {@code FeignAuthErrorDecoderTest} 覆盖。
 */
class RequestUrlConsistencyTest {

	@Test
	void plainTargetAndMethodPath() {
		assertBothSidesAgree("https://api.example.com", "/api/orders/1",
				"https://api.example.com", "/api/orders/1");
	}

	@Test
	void targetWithTrailingSlash() {
		assertBothSidesAgree("https://api.example.com/", "/api/orders/1",
				"https://api.example.com", "/api/orders/1");
	}

	@Test
	void targetCarriesConfiguredBasePath() {
		// Feign 把 base-url 的路径段拼进最终 URL，两侧都必须把它留在 requestPath 里，
		// 由 ServiceMatcher 按配置剥外层前缀
		assertBothSidesAgree("https://api.example.com/v1", "/api/orders/1",
				"https://api.example.com", "/v1/api/orders/1");
	}

	@Test
	void targetBasePathWithTrailingSlash() {
		assertBothSidesAgree("https://api.example.com/v1/", "/api/orders/1",
				"https://api.example.com", "/v1/api/orders/1");
	}

	@Test
	void usesTheBasePathAsRenderedByFeign() {
		// Feign 12 及以前会把 base-url 里的百分号转义解码成字符（%76ersion → version），
		// Feign 13 起原样保留。断言点不是某一种渲染结果，而是拦截器采用 Feign 实际发出的路径
		Rendered rendered = render("https://api.example.com/%76ersion", "/orders", null);
		assertThat(rendered.forward.requestPath).isEqualTo(URI.create(rendered.finalUrl).getRawPath());
		assertThat(rendered.forward.requestPath).endsWith("/orders");
	}

	@Test
	void methodPathWithRepeatedSlashes() {
		assertBothSidesAgree("https://api.example.com", "/api//orders/1",
				"https://api.example.com", "/api/orders/1");
	}

	@Test
	void methodPathWithTrailingSlash() {
		assertBothSidesAgree("https://api.example.com", "/api/orders/",
				"https://api.example.com", "/api/orders");
	}

	@Test
	void methodPathRoot() {
		assertBothSidesAgree("https://api.example.com", "/",
				"https://api.example.com", "/");
	}

	@Test
	void explicitDefaultPortAndHostCaseAreKeptRawOnBothSides() {
		// 两侧都是原样的 scheme://authority，大小写与显式端口由 ServiceMatcher 的 authority 记忆化负责归一
		assertBothSidesAgree("https://API.Example.COM:443", "/api/orders/1",
				"https://API.Example.COM:443", "/api/orders/1");
	}

	@Test
	void nonDefaultPort() {
		assertBothSidesAgree("http://localhost:8080", "/api/orders/1",
				"http://localhost:8080", "/api/orders/1");
	}

	@Test
	void queryStringIsDroppedOnBothSides() {
		// 最终 URL 带查询串，反向必须与正向一样只留路径段
		assertBothSidesAgree("https://api.example.com", "/api/orders", "?id=1&tag=a%20b",
				"https://api.example.com", "/api/orders");
	}

	private static void assertBothSidesAgree(String targetUrl, String methodPath, String expectedBaseUrl,
			String expectedRequestPath) {
		assertBothSidesAgree(targetUrl, methodPath, null, expectedBaseUrl, expectedRequestPath);
	}

	private static void assertBothSidesAgree(String targetUrl, String methodPath, String query,
			String expectedBaseUrl, String expectedRequestPath) {
		Rendered rendered = render(targetUrl, methodPath, query);

		// 核心不变量：Feign 实际发出的 URL，正反两侧拆出来的结果必须一模一样
		assertThat(rendered.reverse.baseUrl)
				.as("baseUrl of %s must agree with the interceptor side", rendered.finalUrl)
				.isEqualTo(rendered.forward.baseUrl);
		assertThat(rendered.reverse.requestPath)
				.as("requestPath of %s must agree with the interceptor side", rendered.finalUrl)
				.isEqualTo(rendered.forward.requestPath);

		assertThat(rendered.forward.baseUrl).isEqualTo(expectedBaseUrl);
		assertThat(rendered.forward.requestPath).isEqualTo(expectedRequestPath);
	}

	private static Rendered render(String targetUrl, String methodPath, String query) {
		// 严格按 Feign 的时序搭模板：BuildTemplateByResolvingArgs 只挂 feignTarget（无 @Param(url=true) 时
		// 不设 target），拦截器在此刻执行，所以它看到的 path() 就是方法路径本身；之后才由
		// HardCodedTarget.apply 补上 target 并生成最终请求，那才是 ErrorDecoder 侧 response.request().url()
		Target.HardCodedTarget<Object> target =
				new Target.HardCodedTarget<>(Object.class, "order-client", targetUrl);
		RequestTemplate template = new RequestTemplate();
		template.feignTarget(target);
		template.method(Request.HttpMethod.GET);
		template.uri(query == null ? methodPath : methodPath + query);

		RecordingServiceMatcher forwardMatcher = new RecordingServiceMatcher();
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setFailOnNoMatch(false);
		new FeignAuthRequestInterceptor(forwardMatcher, null, new HeaderManager(), properties).apply(template);

		// 与 HardCodedTarget.apply 同一动作：补 target 后 url() 即 Feign 真正发出的 URL
		template.target(target.url());
		String finalUrl = template.url();

		RecordingServiceMatcher reverseMatcher = new RecordingServiceMatcher();
		FeignAuthStatusHandler handler = new FeignAuthStatusHandler(reverseMatcher, mock(TokenFetcher.class));
		handler.handle("OrderClient#get", response(401, finalUrl));

		return new Rendered(forwardMatcher, reverseMatcher, finalUrl);
	}

	private static feign.Response response(int status, String url) {
		Request request = Request.create(Request.HttpMethod.GET, url,
				Collections.<String, Collection<String>>emptyMap(),
				null, StandardCharsets.UTF_8, new RequestTemplate());
		return feign.Response.builder()
				.status(status)
				.reason("test")
				.request(request)
				.headers(Collections.<String, Collection<String>>emptyMap())
				.build();
	}

	private static final class Rendered {

		private final RecordingServiceMatcher forward;

		private final RecordingServiceMatcher reverse;

		private final String finalUrl;

		private Rendered(RecordingServiceMatcher forward, RecordingServiceMatcher reverse, String finalUrl) {
			this.forward = forward;
			this.reverse = reverse;
			this.finalUrl = finalUrl;
		}

	}

	/** 只记录传给 {@code match} 的两个参数，空服务表使其恒返回 {@code null}，不影响拆解结果 */
	private static final class RecordingServiceMatcher extends ServiceMatcher {

		private String baseUrl;

		private String requestPath;

		private RecordingServiceMatcher() {
			super(new FeignAuthProperties());
		}

		@Override
		public ResolvedService match(String baseUrl, String requestPath) {
			this.baseUrl = baseUrl;
			this.requestPath = requestPath;
			return super.match(baseUrl, requestPath);
		}

	}

}
