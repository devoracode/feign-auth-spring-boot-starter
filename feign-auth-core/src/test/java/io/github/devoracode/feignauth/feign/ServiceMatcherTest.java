package io.github.devoracode.feignauth.feign;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ServiceMatcher} 的路径作用域、匹配优先级、兜底选择与异常处理测试。
 */
class ServiceMatcherTest {

	/** 与 {@code ServiceMatcher.MAX_URL_CACHE_ENTRIES} 同值；写成字面量是为了让本文件在重写前也能编译。 */
	private static final int EXPECTED_URL_CACHE_CAP = 256;

	@Test
	void longestConfiguredPrefixWins() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "api-key", "/api/orders"),
				service("account", "https://api.example.com", "api-key", "/api")));

		assertThat(matcher.match("https://api.example.com", "/api/orders/1").getServiceName()).isEqualTo("order");
	}

	@Test
	void equalLongestPrefixesAcrossServicesAreAmbiguous() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order-a", "https://api.example.com", "api-key", "/api/orders"),
				service("order-b", "https://api.example.com", "api-key", "/api/orders")));

		assertThatThrownBy(() -> matcher.match("https://api.example.com", "/api/orders/1"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessage("Multiple services matched requestPath=/api/orders/1 for baseUrl=https://api.example.com");
	}

	@Test
	void longerPrefixAppearingLaterClearsTheAmbiguity() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("detail", "https://api.example.com", "api-key", "/api/orders"),
				service("summary", "https://api.example.com", "api-key", "/api/orders"),
				service("deep", "https://api.example.com", "api-key", "/api/orders/item")));

		// 前两个服务等长（歧义），更长的服务排在其后：歧义标记必须被重置，否则合法配置会被误判
		assertThat(matcher.match("https://api.example.com", "/api/orders/item/9").getServiceName()).isEqualTo("deep");
	}

	@Test
	void fallbackServiceIsUsedOnlyWhenNoPrefixMatches() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "api-key", "/api/orders"),
				service("default", "https://api.example.com", "api-key")));

		assertThat(matcher.match("https://api.example.com", "/api/other").getServiceName()).isEqualTo("default");
		assertThat(matcher.match("https://api.example.com", "/api/orders/1").getServiceName()).isEqualTo("order");
	}

	@Test
	void multipleFallbackServicesAreRejected() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("default-a", "https://api.example.com", "api-key"),
				service("default-b", "https://api.example.com", "api-key")));

		assertThatThrownBy(() -> matcher.match("https://api.example.com", "/api/other"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessage("Multiple fallback services configured for baseUrl=https://api.example.com");
	}

	@Test
	void invalidAuthConfigsAreReportedTogetherWithTheirReasons() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", null, "/api/orders"),
				service("account", "https://api.example.com", "oauth", "/api/accounts")));

		assertThatThrownBy(() -> matcher.match("https://api.example.com", "/api/orders/1"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessage("FeignAuth: service(s) matched baseUrl=https://api.example.com but have invalid auth"
						+ " config: order (auth config is missing, expected auth.type 'oauth2' or 'api-key'); "
						+ "account (unsupported auth.type 'oauth', expected 'oauth2' or 'api-key')");
	}

	@Test
	void validServiceStillWinsWhenAnotherServiceOnTheSameAuthorityHasInvalidAuth() {
		// 非法配置只在「匹配范围内一个合法服务都没有」时才报错
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "api-key", "/api/orders"),
				service("broken", "https://api.example.com", "apikey", "/api/accounts")));

		assertThat(matcher.match("https://api.example.com", "/api/orders/1").getServiceName()).isEqualTo("order");
	}

	@Test
	void configuredBaseUrlPathScopesExplicitPrefixes() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com/api/v1", "api-key", "/orders", "/api/v10/orders")));

		ResolvedService resolved = matcher.match("https://api.example.com", "/api/v1/orders/1");
		assertThat(resolved.getServiceName()).isEqualTo("order");
		assertThat(resolved.getRelativeRequestPath()).isEqualTo("/orders/1");
		assertThat(matcher.match("https://api.example.com", "/orders/1")).isNull();
		assertThat(matcher.match("https://api.example.com", "/api/v10/orders/1")).isNull();
	}

	@Test
	void fallbackServicesAreLimitedToTheirBasePaths() {
		String baseUrl = "https://api.example.com";
		Map.Entry<String, FeignAuthProperties.Service> users = service("users", baseUrl + "/v1/users", "oauth2");
		users.getValue().getAuth().setClients(Collections.singletonList(client("default-user")));
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("orders", baseUrl + "/v1/orders/", "api-key"), users));

		ResolvedService atBasePath = matcher.match(baseUrl, "/v1/orders");
		assertThat(atBasePath.getServiceName()).isEqualTo("orders");
		assertThat(atBasePath.getRelativeRequestPath()).isEqualTo("/");
		assertThat(matcher.match(baseUrl, "/v1/orders/1").getServiceName()).isEqualTo("orders");
		assertThat(matcher.match(baseUrl, "/v1/users/1").getServiceName()).isEqualTo("users");
		assertThat(matcher.match(baseUrl, "/v1/orders-archive/1")).isNull();
		assertThat(matcher.match(baseUrl, "/v2/orders/1")).isNull();
	}

	@Test
	void resolvedServiceFromTheTwoArgumentConstructorKeepsTheOriginalPath() {
		ResolvedService resolved = new ResolvedService("orders", new FeignAuthProperties.Service());

		assertThat(resolved.routePathOr("/v1/orders/1")).isEqualTo("/v1/orders/1");
	}

	@Test
	void deepestFallbackWinsButDoesNotOverrideExplicitPrefixes() {
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("orders", baseUrl + "/v1/orders", "api-key"),
				service("root", baseUrl + "/", "api-key"),
				service("v1", baseUrl + "/v1", "api-key"),
				service("summary", baseUrl, "api-key", "/v1/orders/summary")));

		assertThat(matcher.match(baseUrl, "/v1/orders/1").getServiceName()).isEqualTo("orders");
		assertThat(matcher.match(baseUrl, "/v1/users/1").getServiceName()).isEqualTo("v1");
		assertThat(matcher.match(baseUrl, "/v2/orders/1").getServiceName()).isEqualTo("root");
		assertThat(matcher.match(baseUrl, "/v1/orders/summary").getServiceName()).isEqualTo("summary");
	}

	@Test
	void fallbackConflictIsReportedOnlyAtTheMostSpecificBasePath() {
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("default-a", baseUrl + "/api/v1/", "api-key"),
				service("default-b", "HTTPS://API.EXAMPLE.COM:443/api//v1", "api-key"),
				service("orders", baseUrl + "/api/v1/orders", "api-key")));

		assertThatThrownBy(() -> matcher.match(baseUrl, "/api/v1/other"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessage("Multiple fallback services configured for baseUrl=" + baseUrl);
		assertThat(matcher.match(baseUrl, "/api/v1/orders/1").getServiceName()).isEqualTo("orders");
	}

	@Test
	void invalidAuthIsReportedOnlyWithinItsBasePath() {
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(service("broken", baseUrl + "/v1", null)));

		assertThat(matcher.match(baseUrl, "/v2/orders/1")).isNull();
		assertThatThrownBy(() -> matcher.match(baseUrl, "/v1/orders/1"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("broken (auth config is missing");
	}

	@Test
	void ambiguousPathsDoNotSelectScopedCredentials() {
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(service("order", baseUrl + "/v1", "api-key")));

		assertThat(matcher.match(baseUrl, "/v1/orders/./1")).isNull();
		assertThat(matcher.match(baseUrl, "/v1/orders/%2E")).isNull();
		assertThat(matcher.match(baseUrl, "/v1/orders/item%2F123")).isNull();
		assertThat(matcher.match(baseUrl, "/v1/orders;view=compact")).isNull();
		assertThat(matcher.match(baseUrl, "/v1/orders/1.0%20beta").getServiceName()).isEqualTo("order");
	}

	@Test
	void ambiguousPathsDoNotSelectCredentialsScopedByPrefixesWithoutBasePath() {
		// base-url 不带路径时，凭证作用域由 path-prefixes 决定，穿越段同样要拦
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", baseUrl, "api-key", "/api/orders"),
				service("account", baseUrl, "api-key", "/api/accounts")));

		assertThat(matcher.match(baseUrl, "/api/orders/./1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/../accounts/1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/%2e%2e/accounts/1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/item%2F1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders\\1")).isNull();
		// ..; 在容器里等价于 ..，;(%3b) 与 .. 组合也要拦住
		assertThat(matcher.match(baseUrl, "/api/orders/..;/accounts/1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/%2e%2e%3b/accounts/1")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/1;jsessionid=abc")).isNull();
		assertThat(matcher.match(baseUrl, "/api/orders/1.0%20beta").getServiceName()).isEqualTo("order");
	}

	@Test
	void ambiguousPathsStillMatchPureFallbackWithoutBasePath() {
		// 兜底凭证覆盖整个 authority，路径怎么写都在作用域内，不做歧义段拦截
		String baseUrl = "https://api.example.com";
		ServiceMatcher matcher = new ServiceMatcher(properties(service("default", baseUrl, "api-key")));

		assertThat(matcher.match(baseUrl, "/api/orders/./1").getServiceName()).isEqualTo("default");
		assertThat(matcher.match(baseUrl, "/api/orders/item%2F1").getServiceName()).isEqualTo("default");
	}

	@Test
	void authorityComparisonNormalizesCaseAndDefaultPort() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://API.example.com", "api-key", "/api/orders")));

		assertThat(matcher.match("https://api.example.com:443", "/api/orders/1").getServiceName()).isEqualTo("order");
		assertThat(matcher.match("http://api.example.com:443", "/api/orders/1")).isNull();
	}

	@Test
	void unparsableBaseUrlDegradesToRawStringComparison() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "Order-Service ", "api-key", "/api/orders")));

		// 服务发现名不是 URI：退化为去空白+小写的原串，保持旧有字符串比较语义
		assertThat(matcher.match("order-service", "/api/orders/1").getServiceName()).isEqualTo("order");
	}

	@Test
	void requestOnUnknownAuthorityReturnsNull() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "api-key", "/api/orders")));

		assertThat(matcher.match("https://other.example.com", "/api/orders/1")).isNull();
		// 有服务命中 authority 但没有任何前缀命中、也没有 fallback 时同样是 null
		assertThat(matcher.match("https://api.example.com", "/api/unknown")).isNull();
	}

	@Test
	void emptyServicesNeverMatch() {
		ServiceMatcher matcher = new ServiceMatcher(new FeignAuthProperties());

		assertThat(matcher.match("https://api.example.com", "/api/orders/1")).isNull();
	}

	@Test
	void oauth2ClientPrefixesParticipateInLongestMatch() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				oauth2Service("telemetry", "https://api.example.com", "/api/measure", "/api"),
				oauth2Service("billing", "https://api.example.com", "/api/bill")));

		assertThat(matcher.match("https://api.example.com", "/api/measure/read/1").getServiceName())
				.isEqualTo("telemetry");
	}

	@Test
	void authTypeIsParsedIgnoringCaseAndSurroundingWhitespace() {
		// 认证类型收敛为每请求解析一次后，大小写与首尾空白变体的判定必须完全不变
		FeignAuthProperties.Service apiKey = service("order", "https://api.example.com", "Api-Key", "/api/orders")
				.getValue();
		assertThat(new ServiceMatcher(properties(entry("order", apiKey)))
				.match("https://api.example.com", "/api/orders/1").getServiceName()).isEqualTo("order");

		// oauth2 写成一串大写带空格时，client 前缀匹配与 fallback 判定都要照常生效
		FeignAuthProperties.Service oauth2 = service("telemetry", "https://api.example.com", " OAUTH2 ").getValue();
		oauth2.getAuth().setClients(Arrays.asList(client("reading", "/api/measure"), client("fallback")));
		ServiceMatcher matcher = new ServiceMatcher(properties(entry("telemetry", oauth2)));

		assertThat(matcher.match("https://api.example.com", "/api/measure/read/1").getServiceName())
				.isEqualTo("telemetry");
		// oauth2 的 fallback 看的是 default client，而不是 auth.path-prefixes
		assertThat(matcher.match("https://api.example.com", "/api/other").getServiceName()).isEqualTo("telemetry");
	}

	@Test
	void blankAuthTypeIsInvalidAndQuotedVerbatimInTheMessage() {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "   ", "/api/orders")));

		assertThatThrownBy(() -> matcher.match("https://api.example.com", "/api/orders/1"))
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessage("FeignAuth: service(s) matched baseUrl=https://api.example.com but have invalid auth"
						+ " config: order (unsupported auth.type '   ', expected 'oauth2' or 'api-key')");
	}

	@Test
	void urlDerivedValuesAreMemoizedUpToTheCap() throws Exception {
		ServiceMatcher matcher = new ServiceMatcher(properties(
				service("order", "https://api.example.com", "api-key", "/api/orders")));
		ConcurrentMap<?, ?> urlCache = cache(matcher, "urlCache");

		matcher.match("https://api.example.com", "/api/orders/1");
		int afterFirstRequest = urlCache.size();
		matcher.match("https://api.example.com", "/api/orders/2");

		// 同一 URL 重复请求不再重新解析，也不会往缓存里追加条目
		assertThat(urlCache).hasSize(afterFirstRequest);
		assertThat(afterFirstRequest).isPositive();

		// 动态 target URL 不该让缓存无界增长
		for (int i = 0; i < EXPECTED_URL_CACHE_CAP + 50; i++) {
			matcher.match("https://host-" + i + ".example.com", "/api/orders/1");
		}
		assertThat(urlCache).hasSize(EXPECTED_URL_CACHE_CAP);
	}

	/**
	 * 记忆化与缓存上限都无对外契约（重解析与走缓存结果相同），只能反射读内部 map 钉住；
	 * 字段改名时这里当场抛 NoSuchFieldException，不会静默漏。
	 */
	private static ConcurrentMap<?, ?> cache(ServiceMatcher matcher, String fieldName) throws Exception {
		Field field = ServiceMatcher.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		return (ConcurrentMap<?, ?>) field.get(matcher);
	}

	@SafeVarargs
	private static FeignAuthProperties properties(Map.Entry<String, FeignAuthProperties.Service>... services) {
		Map<String, FeignAuthProperties.Service> map = new LinkedHashMap<>();
		for (Map.Entry<String, FeignAuthProperties.Service> service : services) {
			map.put(service.getKey(), service.getValue());
		}
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(map);
		return properties;
	}

	private static Map.Entry<String, FeignAuthProperties.Service> service(String name, String baseUrl, String type,
			String... prefixes) {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(baseUrl);
		if (type == null) {
			// P1-b 语义：per-service auth 显式置空不做兜底，匹配期按非法配置快速失败
			service.setAuth(null);
			return entry(name, service);
		}
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType(type);
		auth.setValue("sk-test");
		if (prefixes.length > 0) {
			auth.setPathPrefixes(Arrays.asList(prefixes));
		}
		service.setAuth(auth);
		return entry(name, service);
	}

	private static FeignAuthProperties.Client client(String id, String... prefixes) {
		FeignAuthProperties.Client client = new FeignAuthProperties.Client();
		client.setId(id);
		client.setSecret("secret");
		client.setPathPrefixes(Arrays.asList(prefixes));
		return client;
	}

	private static Map.Entry<String, FeignAuthProperties.Service> oauth2Service(String name, String baseUrl,
			String... prefixes) {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(baseUrl);
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType("oauth2");
		auth.setTokenUrl(baseUrl + "/oauth/token");
		List<FeignAuthProperties.Client> clients = new ArrayList<>();
		for (String prefix : prefixes) {
			FeignAuthProperties.Client client = new FeignAuthProperties.Client();
			client.setId(name);
			client.setSecret("secret");
			client.setPathPrefixes(Collections.singletonList(prefix));
			clients.add(client);
		}
		auth.setClients(clients);
		service.setAuth(auth);
		return entry(name, service);
	}

	private static Map.Entry<String, FeignAuthProperties.Service> entry(String name,
			FeignAuthProperties.Service service) {
		return new AbstractMap.SimpleEntry<>(name, service);
	}

}
