package io.github.devoracode.feignauth.feign;

import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.SearchStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.Assert;

/**
 * 注册认证请求拦截器、错误解码器与重试器的 Feign 客户端配置。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
public class FeignClientConfig {

	private final ServiceMatcher serviceMatcher;

	private final ObjectProvider<TokenFetcher> tokenFetcherProvider;

	private final HeaderManager headerManager;

	private final FeignAuthProperties properties;

	public FeignClientConfig(ServiceMatcher serviceMatcher, ObjectProvider<TokenFetcher> tokenFetcherProvider,
	                         HeaderManager headerManager, FeignAuthProperties properties) {
		Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
		Assert.notNull(headerManager, "headerManager must not be null");
		Assert.notNull(properties, "properties must not be null");
		this.serviceMatcher = serviceMatcher;
		// 只持有 ObjectProvider：构造这个配置类时不该顺带解析 TokenFetcher，留给各 @Bean 方法按需取
		this.tokenFetcherProvider = tokenFetcherProvider;
		this.headerManager = headerManager;
		this.properties = properties;
	}

	/**
	 * 创建根据服务配置注入鉴权头的 Feign 拦截器。
	 * <p>例：{@code Feign.builder().requestInterceptor(config.feignAuthRequestInterceptor())}。
	 * @return 鉴权请求拦截器
	 */
	@Bean
	public RequestInterceptor feignAuthRequestInterceptor() {
		return new FeignAuthRequestInterceptor(this.serviceMatcher, this.tokenFetcherProvider.getIfAvailable(),
			this.headerManager, this.properties);
	}

	/**
	 * 创建识别令牌过期、驱逐缓存并分类远端错误的 Feign 解码器。
	 *
	 * <p>条件只查当前客户端子上下文：使用方在同一 {@code @FeignClient(configuration = ...)}
	 * 里声明自己的 {@code ErrorDecoder} 时本 Bean 让位，避免按类型查找出现两个候选。
	 *
	 * <p>例：{@code Feign.builder().errorDecoder(config.feignAuthErrorDecoder())}。
	 * @return 鉴权错误解码器
	 */
	@Bean
	@ConditionalOnMissingBean(value = ErrorDecoder.class, search = SearchStrategy.CURRENT)
	public ErrorDecoder feignAuthErrorDecoder() {
		return new FeignAuthErrorDecoder(this.serviceMatcher, this.tokenFetcherProvider.getIfAvailable());
	}

	/**
	 * 创建按目标服务选择策略的安全重试器。
	 *
	 * <p>该 Bean 始终注册并标记为 primary，防止 Spring Cloud 或应用上下文中的全局 Retryer
	 * 绕过服务级配置。重放行为统一由 {@code feign-auth.services.<name>.retry} 控制，
	 * 自定义 {@code Retryer} 不属于受支持的扩展点。
	 *
	 * <p>例：{@code Feign.builder().retryer(config.feignAuthRetryer())}。
	 * @return 服务感知的安全重试器
	 */
	@Bean
	@Primary
	public Retryer feignAuthRetryer() {
		return new SafeMethodRetryer(this.serviceMatcher);
	}

}
