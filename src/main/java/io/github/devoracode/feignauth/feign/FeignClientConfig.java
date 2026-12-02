package io.github.devoracode.feignauth.feign;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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

	private final ObjectMapper objectMapper;

	private final FeignAuthProperties properties;

	public FeignClientConfig(ServiceMatcher serviceMatcher, ObjectProvider<TokenFetcher> tokenFetcherProvider,
	                         HeaderManager headerManager, ObjectMapper objectMapper,
	                         FeignAuthProperties properties) {
		Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
		Assert.notNull(headerManager, "headerManager must not be null");
		Assert.notNull(objectMapper, "objectMapper must not be null");
		Assert.notNull(properties, "properties must not be null");
		this.serviceMatcher = serviceMatcher;
		// 只持有 ObjectProvider：构造这个配置类时不该顺带解析 TokenFetcher，留给各 @Bean 方法按需取
		this.tokenFetcherProvider = tokenFetcherProvider;
		this.headerManager = headerManager;
		this.objectMapper = objectMapper;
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
	 * <p>例：{@code Feign.builder().errorDecoder(config.feignAuthErrorDecoder())}。
	 * @return 鉴权错误解码器
	 */
	@Bean
	public ErrorDecoder feignAuthErrorDecoder() {
		return new FeignAuthErrorDecoder(this.serviceMatcher, this.tokenFetcherProvider.getIfAvailable(),
			this.objectMapper);
	}

	/**
	 * 创建默认重试器，只允许 GET、HEAD、OPTIONS 各重放至多一次。
	 * <p>例：{@code Feign.builder().retryer(config.feignAuthRetryer())}。
	 * @return 默认重试器
	 */
	@Bean
	@ConditionalOnMissingBean(Retryer.class)
	public Retryer feignAuthRetryer() {
		return new SafeMethodRetryer();
	}

}
