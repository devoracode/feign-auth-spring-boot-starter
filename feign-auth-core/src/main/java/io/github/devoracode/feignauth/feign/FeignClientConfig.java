package io.github.devoracode.feignauth.feign;

import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.SearchStrategy;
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
@Slf4j
public class FeignClientConfig implements BeanFactoryAware {

	private final ServiceMatcher serviceMatcher;

	private final ObjectProvider<TokenFetcher> tokenFetcherProvider;

	private final HeaderManager headerManager;

	private final FeignAuthProperties properties;

	private ObjectProvider<Retryer> retryerProvider;

	public FeignClientConfig(ServiceMatcher serviceMatcher, ObjectProvider<TokenFetcher> tokenFetcherProvider,
	                         HeaderManager headerManager, ObjectProvider<Retryer> retryerProvider,
	                         FeignAuthProperties properties) {
		Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
		Assert.notNull(headerManager, "headerManager must not be null");
		Assert.notNull(retryerProvider, "retryerProvider must not be null");
		Assert.notNull(properties, "properties must not be null");
		this.serviceMatcher = serviceMatcher;
		// 只持有 ObjectProvider：构造这个配置类时不该顺带解析 TokenFetcher，留给各 @Bean 方法按需取
		this.tokenFetcherProvider = tokenFetcherProvider;
		this.headerManager = headerManager;
		this.retryerProvider = retryerProvider;
		this.properties = properties;
	}

	@Override
	public void setBeanFactory(BeanFactory beanFactory) {
		// 从当前容器查找 Retryer，包含本配置类声明的 Bean。
		this.retryerProvider = beanFactory.getBeanProvider(Retryer.class);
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
	 * 与 {@code feignAuthRetryer} 相同，自定义配置类需要排在 {@code FeignClientConfig} 之前。
	 *
	 * <p>例：{@code Feign.builder().errorDecoder(config.feignAuthErrorDecoder())}。
	 * @return 鉴权错误解码器
	 */
	@Bean
	@ConditionalOnMissingBean(value = ErrorDecoder.class, search = SearchStrategy.CURRENT)
	public ErrorDecoder feignAuthErrorDecoder() {
		return new FeignAuthErrorDecoder(this.serviceMatcher, this.tokenFetcherProvider.getIfAvailable());
	}

	@Bean
	SmartInitializingSingleton feignAuthRetryerWarning() {
		return this::warnIfRetryerReplaced;
	}

	/**
	 * 启动期自检：最终生效的 {@code Retryer} 不是内置的 {@link SafeMethodRetryer} 时告警。
	 *
	 * <p>内置重试器重放 GET、HEAD、OPTIONS，以及配置为安全查询的 POST 路径；换成别的实现后，
	 * 其他写请求（未放行的 POST/PUT/PATCH/DELETE）在令牌过期或传输失败时也可能被重放。告警只点名事实，
	 * 不代替使用方做决定：显式声明自己的 {@code Retryer} 本身就是一种接管。
	 */
	private void warnIfRetryerReplaced() {
		Retryer retryer = this.retryerProvider.getIfUnique();
		if (retryer == null || retryer instanceof SafeMethodRetryer) {
			return;
		}
		log.warn("FeignAuth: 当前生效的 Retryer 是 {}，已顶替内置的 SafeMethodRetryer；"
				+ "非幂等方法（POST/PUT/DELETE）将随该重试器被重放，重复写操作的风险由此而来。"
				+ "若这是有意为之可忽略本条", retryer.getClass().getName());
	}

	/** 让唯一的客户端 Retryer 优先参与 Feign Builder 注入，并保留同一容器多个候选的解析规则。 */
	@Bean
	static BeanFactoryPostProcessor feignAuthClientRetryerPriority() {
		return beanFactory -> {
			if (beanFactory.getParentBeanFactory() == null) {
				return;
			}
			String[] localRetryers = beanFactory.getBeanNamesForType(Retryer.class, true, false);
			if (localRetryers.length == 1 && beanFactory.containsBeanDefinition(localRetryers[0])) {
				beanFactory.getBeanDefinition(localRetryers[0]).setPrimary(true);
			}
		};
	}

	/**
	 * 创建默认重试器，只允许 GET、HEAD、OPTIONS 各重放至多一次。
	 *
	 * <p>条件只查当前客户端子上下文（{@code search = CURRENT}）。唯一的客户端
	 * {@code Retryer} 优先于应用上下文中的 {@code Retryer}。要为某个客户端改用自己的
	 * 重试策略，把 {@code Retryer} 声明在该客户端的 {@code @FeignClient(configuration = ...)} 里即可。
	 *
	 * <p>例：{@code Feign.builder().retryer(config.feignAuthRetryer())}。
	 * @return 默认重试器
	 */
	@Bean
	@ConditionalOnMissingBean(value = Retryer.class, search = SearchStrategy.CURRENT)
	public Retryer feignAuthRetryer() {
		return new SafeMethodRetryer(this.properties.getRetry().getPostQueryPathPrefixes());
	}

}
