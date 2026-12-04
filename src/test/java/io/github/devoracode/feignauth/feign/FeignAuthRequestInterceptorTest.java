package io.github.devoracode.feignauth.feign;

import ch.qos.logback.classic.Level;
import feign.RequestTemplate;
import feign.Target;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.header.HeaderCustomizer;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.header.RequestContext;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link FeignAuthRequestInterceptor} 的测试，重点验证 Feign 在重试过程中对同一模板重复应用拦截器时 header 注入的幂等性。
 */
class FeignAuthRequestInterceptorTest {

	@Test
	void blankTokenPrefixIsTreatedAsNoPrefix() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setTokenPrefix(" ");
			auth.setValue("sk-test");
		});
		RequestTemplate template = template("https://api.example.com", "/api/orders/1");

		interceptorWith(service, null).apply(template);

		// 空白前缀与未配置同义（header-name/token-header 已用 defaultIfBlank 口径）：
		// 不能把笔误的空格拼到凭证前面
		assertThat(template.headers().get("Authorization")).containsExactly("sk-test");
	}

	@Test
	void apiKeyHeaderKeepsSingleValueAfterRepeatedApply() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setTokenPrefix("Bearer ");
			auth.setValue("sk-new");
		});

		RequestTemplate template = template("https://api.example.com", "/api/orders/1");
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);

		interceptor.apply(template);
		// 模拟重试重新应用拦截器之前发生了 token 轮换
		service.getAuth().setValue("sk-refreshed");
		interceptor.apply(template);

		assertThat(template.headers().get("Authorization")).containsExactly("Bearer sk-refreshed");
	}

	@Test
	void oauth2TokenHeaderKeepsSingleValueAfterRepeatedApply() {
		FeignAuthProperties.Service service = service("oauth2", auth -> {
			auth.setTokenHeader("x-token");
			auth.setClients(Collections.singletonList(new FeignAuthProperties.Client()));
		});
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.getToken(anyString(), anyString())).thenReturn("old-token", "new-token");

		FeignAuthRequestInterceptor interceptor = interceptorWith(service, tokenFetcher);
		RequestTemplate template = template("https://api.example.com", "/api/data");

		interceptor.apply(template);
		interceptor.apply(template);

		assertThat(template.headers().get("x-token")).containsExactly("new-token");
	}

	@Test
	void oauth2ServiceWithoutTokenFetcherFailsAsConfigurationError() {
		// FeignClientConfig 单独使用且上下文没有 TokenFetcher 时，getIfAvailable() 返回 null；
		// 此时必须是 apply 声明的 FeignAuthConfigurationException，而不是 Spring Assert 的 IllegalArgumentException
		FeignAuthProperties.Service service = service("oauth2", auth -> {
			auth.setTokenHeader("x-token");
			auth.setClients(Collections.singletonList(new FeignAuthProperties.Client()));
		});
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);
		RequestTemplate template = template("https://api.example.com", "/api/data");

		assertThatThrownBy(() -> interceptor.apply(template))
			.isInstanceOf(FeignAuthConfigurationException.class)
			.hasMessageContaining("no TokenFetcher")
			.hasMessageContaining("order");
	}

	@Test
	void customStaticHeadersKeepSingleValueAfterRepeatedApply() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setValue("sk-test");
			auth.setRequestHeaders(Collections.singletonMap("X-App-Id", "my-app"));
		});

		RequestTemplate template = template("https://api.example.com", "/api/data");
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);

		interceptor.apply(template);
		interceptor.apply(template);

		assertThat(template.headers().get("X-App-Id")).containsExactly("my-app");
	}

	@Test
	void throwsByDefaultWhenServiceNotFound() {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(
			new ServiceMatcher(properties), null, new HeaderManager(), properties);

		RequestTemplate template = template("https://unknown.example.com", "/api/data");

		org.junit.jupiter.api.Assertions.assertThrows(
			io.github.devoracode.feignauth.exception.FeignAuthConfigurationException.class,
			() -> interceptor.apply(template));
	}

	@Test
	void warnsButProceedsWhenFailOnNoMatchDisabledAndServiceNotFound() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setFailOnNoMatch(false);
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(
			new ServiceMatcher(properties), null, new HeaderManager(), properties);

		RequestTemplate template = template("https://unknown.example.com", "/api/data");

		interceptor.apply(template);
		assertThat(template.headers()).isEmpty();
	}

	@Test
	void authTypeVariantsResolveToTheSameBranchAfterTypeIsParsedOnce() {
		FeignAuthProperties.Service apiKey = service("Api-Key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-test");
		});
		RequestTemplate apiKeyTemplate = template("https://api.example.com", "/api/data");
		interceptorWith(apiKey, null).apply(apiKeyTemplate);

		FeignAuthProperties.Service oauth2 = service(" OAUTH2 ", auth -> {
			auth.setTokenHeader("x-token");
			auth.setClients(Collections.singletonList(new FeignAuthProperties.Client()));
		});
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.getToken(anyString(), anyString())).thenReturn("tok");
		RequestTemplate oauth2Template = template("https://api.example.com", "/api/data");
		interceptorWith(oauth2, tokenFetcher).apply(oauth2Template);

		// 大小写与首尾空白的 type 变体必须仍然走对分支、拿到对的 header
		assertThat(apiKeyTemplate.headers().get("Authorization")).containsExactly("sk-test");
		assertThat(oauth2Template.headers().get("x-token")).containsExactly("tok");
	}

	@Test
	void nullConfigBranchesStillFailWithConfigExceptionInsteadOfNpe() {
		FeignAuthProperties properties = new FeignAuthProperties();
		// 自定义 @Bean 场景可能把全局配置节点显式置空，此处必须仍是可读的配置异常而不是 NPE
		properties.setCache(null);
		properties.setHttp(null);
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(
			new ServiceMatcher(properties), null, new HeaderManager(), properties);

		RequestTemplate template = template("https://unknown.example.com", "/api/data");

		assertThat(org.junit.jupiter.api.Assertions.assertThrows(
			io.github.devoracode.feignauth.exception.FeignAuthConfigurationException.class,
			() -> interceptor.apply(template)).getMessage()).contains("fail-on-no-match");
	}

	@Test
	void apiKeyHeaderAppliedWhenTargetUrlCarriesConfiguredBasePath() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-test");
			auth.setPathPrefixes(Collections.singletonList("/api/orders"));
		});
		service.setBaseUrl("https://api.example.com/v1");

		RequestTemplate template = template("https://api.example.com/v1", "/api/orders/1");
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);

		interceptor.apply(template);

		assertThat(template.headers().get("Authorization")).containsExactly("sk-test");
	}

	@Test
	void noMatchFailureMessageListsConfiguredServices() {
		FeignAuthProperties.Service service = service("api-key", auth -> auth.setValue("sk-test"));
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("order-api", service);
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(new ServiceMatcher(properties),
			null, new HeaderManager(), properties);

		RequestTemplate template = template("https://unknown.example.com", "/api/data");

		assertThat(org.junit.jupiter.api.Assertions.assertThrows(
			io.github.devoracode.feignauth.exception.FeignAuthConfigurationException.class,
			() -> interceptor.apply(template)).getMessage())
				.contains("order-api")
				.contains("https://api.example.com")
				.contains("fail-on-no-match");
	}

	@Test
	void throwsOnUnsupportedAuthTypeEvenWhenFailOnNoMatchDisabled() {
		FeignAuthProperties.Service service = service("oauth", auth -> auth.setValue("ignored"));
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setFailOnNoMatch(false);
		properties.getServices().put("order", service);
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(new ServiceMatcher(properties),
			null, new HeaderManager(), properties);

		RequestTemplate template = template("https://api.example.com", "/api/data");

		assertThat(org.junit.jupiter.api.Assertions.assertThrows(
			io.github.devoracode.feignauth.exception.FeignAuthConfigurationException.class,
			() -> interceptor.apply(template)).getMessage()).contains("auth.type");
	}

	@Test
	void apiKeyHeaderAppliedWhenMethodPathCarriesRepeatedSlashes() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-test");
			auth.setPathPrefixes(Collections.singletonList("/api/orders"));
		});

		RequestTemplate template = template("https://api.example.com", "/api//orders/1");
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);

		interceptor.apply(template);

		// 与 FeignAuthStatusHandler 侧同一口径：不折叠重复斜杠这里就匹配不到 /api/orders，请求会裸发
		assertThat(template.headers().get("Authorization")).containsExactly("sk-test");
	}

	@Test
	void apiKeyHeaderAppliedWhenBaseUrlCarriesRepeatedSlashes() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-test");
			auth.setPathPrefixes(Collections.singletonList("/orders"));
		});
		// base-url 中间带 // 时，配置侧路径也要折叠后才剥得掉外层前缀，
		// 否则匹配不到服务，会按 fail-on-no-match 直接抛配置异常
		service.setBaseUrl("https://api.example.com/api//v1");

		RequestTemplate template = template("https://api.example.com/api//v1", "/orders/1");
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);

		interceptor.apply(template);

		assertThat(template.headers().get("Authorization")).containsExactly("sk-test");
	}

	@Test
	void everyUnmatchedRequestLogsAWarnWithoutThrottling() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setFailOnNoMatch(false);
		FeignAuthRequestInterceptor interceptor = new FeignAuthRequestInterceptor(
			new ServiceMatcher(properties), null, new HeaderManager(), properties);

		LogCaptures warnings = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			interceptor.apply(template("https://unknown.example.com", "/api/data"));
			interceptor.apply(template("https://unknown.example.com", "/api/other"));
			interceptor.apply(template("https://another.example.com", "/api/data"));
		} finally {
			warnings.detach();
		}

		// 未匹配请求不再按 baseUrl 去重：每个请求都记一条 WARN，也不降级为 DEBUG
		assertThat(warnings.count(Level.WARN)).isEqualTo(3);
		assertThat(warnings.count(Level.DEBUG)).isZero();
		assertThat(warnings.contains(Level.WARN, "sending without auth")).isTrue();
		assertThat(warnings.contains(Level.WARN, "warned once")).isFalse();
	}
		
	@Test
	void customizerOverwritingTheAuthHeaderIsReportedButStillWins() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-real");
		});
		FeignAuthRequestInterceptor interceptor = interceptorWithCustomizer(service,
				settingHeader("Authorization", "Bearer someone-else"));
		RequestTemplate template = template("https://api.example.com", "/api/orders/1");

		LogCaptures warnings = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			interceptor.apply(template);
		}
		finally {
			warnings.detach();
		}

		// 定制器跑在认证头之后、合并时又是「先清除同名再写入」：同名会把凭证顶掉，
		// 请求带着错误凭证发出、远端只回 401，本地原本毫无线索。starter 不改写使用方的值，
		// 但必须留下痕迹
		assertThat(warnings.contains(Level.WARN, "Authorization")).isTrue();
		assertThat(warnings.contains(Level.WARN, "order")).isTrue();
		assertThat(template.headers().get("Authorization")).containsExactly("Bearer someone-else");
	}

	@Test
	void customizerOverwritingTheAuthHeaderWithDifferentCaseIsReported() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-real");
		});
		FeignAuthRequestInterceptor interceptor = interceptorWithCustomizer(service,
				settingHeader("authorization", "Bearer someone-else"));
		RequestTemplate template = template("https://api.example.com", "/api/orders/1");

		LogCaptures warnings = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			interceptor.apply(template);
		}
		finally {
			warnings.detach();
		}

		// HTTP 头名不区分大小写：定制器写 authorization 同样会顶掉 Authorization
		assertThat(warnings.contains(Level.WARN, "Authorization")).isTrue();
	}

	@Test
	void staticRequestHeaderWithTheAuthHeaderNameIsReported() {
		// 静态 request-headers 与认证头同名同样是覆盖（README 已写明「不要使用同名键」），
		// 这里也留一条 WARN
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-real");
			auth.setRequestHeaders(Collections.singletonMap("Authorization", "Bearer static"));
		});
		FeignAuthRequestInterceptor interceptor = interceptorWith(service, null);
		RequestTemplate template = template("https://api.example.com", "/api/orders/1");

		LogCaptures warnings = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			interceptor.apply(template);
		}
		finally {
			warnings.detach();
		}

		assertThat(warnings.contains(Level.WARN, "Authorization")).isTrue();
		assertThat(template.headers().get("Authorization")).containsExactly("Bearer static");
	}

	@Test
	void noWarningWhenTheAuthHeaderIsNotOverwritten() {
		FeignAuthProperties.Service service = service("api-key", auth -> {
			auth.setHeaderName("Authorization");
			auth.setValue("sk-real");
		});
		FeignAuthRequestInterceptor interceptor = interceptorWithCustomizer(service,
				settingHeader("X-App-Id", "my-app"));
		RequestTemplate template = template("https://api.example.com", "/api/orders/1");

		LogCaptures warnings = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			interceptor.apply(template);
		}
		finally {
			warnings.detach();
		}

		assertThat(warnings.count(Level.WARN)).isZero();
		assertThat(template.headers().get("Authorization")).containsExactly("sk-real");
	}

	private static HeaderCustomizer settingHeader(String name, String value) {
		return new HeaderCustomizer() {
			@Override
			public boolean supports(String serviceName, FeignAuthProperties.Service candidate) {
				return true;
			}

			@Override
			public void customize(RequestContext context, HttpHeaders headers) {
				headers.set(name, value);
			}
		};
	}

	private static FeignAuthRequestInterceptor interceptorWithCustomizer(FeignAuthProperties.Service service,
			HeaderCustomizer customizer) {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("order", service);
		return new FeignAuthRequestInterceptor(new ServiceMatcher(properties), null,
				new HeaderManager(Collections.singletonList(customizer)), properties);
	}

	private static FeignAuthRequestInterceptor interceptorWith(FeignAuthProperties.Service service,
			TokenFetcher tokenFetcher) {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("order", service);
		return new FeignAuthRequestInterceptor(new ServiceMatcher(properties), tokenFetcher, new HeaderManager(),
			properties);
	}

	private static FeignAuthProperties.Service service(String type,
			java.util.function.Consumer<FeignAuthProperties.Auth> customizer) {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("https://api.example.com");
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType(type);
		customizer.accept(auth);
		service.setAuth(auth);
		return service;
	}

	private static RequestTemplate template(String baseUrl, String path) {
		RequestTemplate template = new RequestTemplate();
		template.feignTarget(new Target.HardCodedTarget<>(Object.class, "order-client", baseUrl));
		template.uri(path);
		return template;
	}

}
