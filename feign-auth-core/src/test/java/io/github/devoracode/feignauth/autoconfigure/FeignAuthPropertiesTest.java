package io.github.devoracode.feignauth.autoconfigure;

import ch.qos.logback.classic.Level;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.feign.LogCaptures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeignAuthPropertiesTest {

	@Test
	void bindsApplicationDemoConfiguration() throws Exception {
		MutablePropertySources propertySources = new MutablePropertySources();
		YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
		loader.load("application-demo", new ClassPathResource("application-demo.yml"))
				.forEach(propertySources::addLast);

		FeignAuthProperties properties = new Binder(ConfigurationPropertySources.from(propertySources))
				.bind("feign-auth", Bindable.of(FeignAuthProperties.class))
				.orElseThrow(IllegalStateException::new);
		properties.afterPropertiesSet();

		assertThat(properties.getServices()).containsKeys("measure", "measure-2", "psr", "ast", "cons", "cons2", "cons3");

		// 全局项现在直接挂在 feign-auth 下，缩进写错会静默绑不上并保持默认值
		assertThat(properties.getCache().getProvider()).isEqualTo("redis");
		FeignAuthProperties.Redis redis = properties.getCache().getRedis();
		assertThat(redis.getKeyPrefix()).isEqualTo("feign-auth:demo:");
		assertThat(redis.getLockMaxRetries()).isEqualTo(8);
		assertThat(redis.getLockTtlSeconds()).isEqualTo(45L);

		FeignAuthProperties.Auth measureAuth = properties.getServices().get("measure").getAuth();
		assertThat(measureAuth.getType()).isEqualTo("oauth2");
		assertThat(measureAuth.getTokenUrl()).isEqualTo("https://api.service-a.com/oauth/token");
		assertThat(measureAuth.getTokenHeader()).isEqualTo("x-token");
		assertThat(measureAuth.getRequestFields().getClientId()).isEqualTo("clientId");
		assertThat(measureAuth.getRequestFields().getClientSecret()).isEqualTo("clientSecret");
		assertThat(measureAuth.getRequestFields().getGrantType()).isEqualTo("grantType");
		assertThat(measureAuth.getClients()).hasSize(2);
		assertThat(measureAuth.getClients().get(0).getId()).isEqualTo("xxxxxxeeeee");
		assertThat(measureAuth.getClients().get(0).getPathPrefixes()).containsExactly("/api/measure/event", "/api/measure/event2");
		assertThat(measureAuth.getClients().get(1).isDefaultClient()).isTrue();

		FeignAuthProperties.Auth consAuth = properties.getServices().get("cons").getAuth();
		assertThat(consAuth.isApiKey()).isTrue();
		assertThat(consAuth.resolveHeaderName()).isEqualTo("Authorization");
		assertThat(consAuth.getValue()).isEqualTo("sk-xxxxxxxxxxxxxxxx");
		assertThat(consAuth.getPathPrefixes()).containsExactly("/api/orders");
	}

	@Test
	void demoKeyPrefixDoesNotDuplicateTheRedisKeySuffixes() throws Exception {
		// RedisTokenStore 拼 token:、RedisLockProvider 拼 lock:，前缀是它们之上的命名空间。
		// 前缀里再写一遍这两个后缀，实际键会叠成 feign-auth:token:token:... 与
		// feign-auth:token:lock:...——令牌键与锁键还会落进同一个命名空间
		MutablePropertySources propertySources = new MutablePropertySources();
		YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
		loader.load("application-demo", new ClassPathResource("application-demo.yml"))
				.forEach(propertySources::addLast);

		FeignAuthProperties properties = new Binder(ConfigurationPropertySources.from(propertySources))
				.bind("feign-auth", Bindable.of(FeignAuthProperties.class))
				.orElseThrow(IllegalStateException::new);

		String keyPrefix = properties.getCache().getRedis().getKeyPrefix();
		assertThat(keyPrefix).doesNotEndWith("token:").doesNotEndWith("lock:");
	}

	@Test
	void defaultsPassStartupValidation() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.afterPropertiesSet();
		assertThat(properties.getCache().getRedis().getLockMaxRetries()).isEqualTo(60);
		assertThat(properties.getCache().getRedis().getLockTtlSeconds()).isEqualTo(30L);
	}

	@Test
	void bindsServiceRetryConfiguration() {
		MutablePropertySources propertySources = new MutablePropertySources();
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("feign-auth.services.search.retry.strategy", "NEVER_RETRY");
		values.put("feign-auth.services.search.retry.max-attempts", "3");
		values.put("feign-auth.services.search.retry.initial-backoff", "250ms");
		values.put("feign-auth.services.search.retry.max-backoff", "2s");
		values.put("feign-auth.services.search.retry.retry-on.token-expired", "false");
		values.put("feign-auth.services.search.retry.retry-on.transport-error", "false");
		values.put("feign-auth.services.search.retry.always-retry-methods", "GET,POST");
		values.put("feign-auth.services.search.retry.path-prefixes.POST[0]", "/api/search");
		propertySources.addLast(new MapPropertySource("retry", values));

		FeignAuthProperties properties = new Binder(ConfigurationPropertySources.from(propertySources))
				.bind("feign-auth", Bindable.of(FeignAuthProperties.class))
				.orElseThrow(IllegalStateException::new);

		FeignAuthProperties.Retry retry = properties.getServices().get("search").getRetry();
		assertThat(retry.getStrategy()).isEqualTo(FeignAuthProperties.Retry.Strategy.NEVER_RETRY);
		assertThat(retry.getMaxAttempts()).isEqualTo(3);
		assertThat(retry.getInitialBackoff()).isEqualTo(Duration.ofMillis(250));
		assertThat(retry.getMaxBackoff()).isEqualTo(Duration.ofSeconds(2));
		assertThat(retry.getRetryOn().isTokenExpired()).isFalse();
		assertThat(retry.getRetryOn().isTransportError()).isFalse();
		assertThat(retry.getAlwaysRetryMethods()).containsExactly("GET", "POST");
		assertThat(retry.getPathPrefixes()).containsEntry("POST", Collections.singletonList("/api/search"));
	}

	@Test
	void serviceRetryDefaultsPreserveSafeBehavior() {
		FeignAuthProperties.Retry retry = new FeignAuthProperties.Service().getRetry();

		assertThat(retry.getStrategy()).isEqualTo(FeignAuthProperties.Retry.Strategy.DEFAULT);
		assertThat(retry.getMaxAttempts()).isEqualTo(2);
		assertThat(retry.getInitialBackoff()).isEqualTo(Duration.ofMillis(100));
		assertThat(retry.getMaxBackoff()).isEqualTo(Duration.ofSeconds(1));
		assertThat(retry.getRetryOn().isTokenExpired()).isTrue();
		assertThat(retry.getRetryOn().isTransportError()).isTrue();
		assertThat(retry.getAlwaysRetryMethods()).containsExactly("GET", "HEAD", "OPTIONS");
		assertThat(retry.getPathPrefixes()).isEmpty();
	}

	@Test
	void rejectsInvalidServiceRetryConfiguration() {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("https://api.example.com");
		service.getRetry().setMaxAttempts(0);
		properties.getServices().put("search", service);

		assertThatThrownBy(properties::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.search.retry.max-attempts");
	}

	@Test
	void servicesKeepInsertionOrder() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("zeta", new FeignAuthProperties.Service());
		properties.getServices().put("alpha", new FeignAuthProperties.Service());

		// 报错信息里的服务清单依赖这个顺序：HashMap 会退化成哈希序
		assertThat(properties.getServices()).isInstanceOf(LinkedHashMap.class);
		assertThat(properties.getServices().keySet()).containsExactly("zeta", "alpha");
	}

	@Test
	void boundServicesDoNotFallBackToHashMap() throws Exception {
		MutablePropertySources propertySources = new MutablePropertySources();
		YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
		loader.load("application-demo", new ClassPathResource("application-demo.yml"))
				.forEach(propertySources::addLast);

		FeignAuthProperties properties = new Binder(ConfigurationPropertySources.from(propertySources))
				.bind("feign-auth", Bindable.of(FeignAuthProperties.class))
				.orElseThrow(IllegalStateException::new);

		// 绑定时把配置合并进字段原有的实例，合并结果仍是 LinkedHashMap：
		// 服务清单的输出顺序不会因为配置绑定而退化成哈希序
		assertThat(properties.getServices()).isInstanceOf(LinkedHashMap.class);
		assertThat(properties.getServices().keySet()).contains("measure", "measure-2", "psr", "ast", "cons");
	}

	@Test
	void poolSizesMustBePositive() {
		FeignAuthProperties maxTotal = new FeignAuthProperties();
		maxTotal.getHttp().setMaxTotal(0);
		assertThatThrownBy(maxTotal::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.http.max-total");

		FeignAuthProperties perRoute = new FeignAuthProperties();
		perRoute.getHttp().setDefaultMaxPerRoute(0);
		assertThatThrownBy(perRoute::afterPropertiesSet)
				.hasMessageContaining("feign-auth.http.default-max-per-route");
	}

	@Test
	void timeoutsMustBePositiveAndNonNull() {
		// 0 在 RequestConfig 里是无限等待，负值被 toMillis 钳成 0，同样永远挂起
		FeignAuthProperties zero = new FeignAuthProperties();
		zero.getHttp().setSocketTimeout(Duration.ZERO);
		assertThatThrownBy(zero::afterPropertiesSet).hasMessageContaining("feign-auth.http.socket-timeout");

		FeignAuthProperties negative = new FeignAuthProperties();
		negative.getHttp().setConnectTimeout(Duration.ofSeconds(-1));
		assertThatThrownBy(negative::afterPropertiesSet).hasMessageContaining("feign-auth.http.connect-timeout");

		FeignAuthProperties absent = new FeignAuthProperties();
		absent.getHttp().setConnectionRequestTimeout(null);
		assertThatThrownBy(absent::afterPropertiesSet)
				.hasMessageContaining("feign-auth.http.connection-request-timeout");

		// 不足 1 毫秒的值四舍五入后同样是 0 = 无限等待。启动期必须与 OAuth2TokenRequestClient.toMillis
		// 同一口径：使用方自定义 TokenFetcher Bean 时内嵌配置整组让位、客户端 Bean 不再创建，
		// 启动校验是这类值唯一的拦截点
		FeignAuthProperties subMillisecond = new FeignAuthProperties();
		subMillisecond.getHttp().setSocketTimeout(Duration.ofNanos(500_000L));
		assertThatThrownBy(subMillisecond::afterPropertiesSet)
				.hasMessageContaining("feign-auth.http.socket-timeout");
	}

	@Test
	void hugeTimeoutIsAcceptedInsteadOfOverflowingToArithmeticException() {
		// Duration.toMillis() 内部是 multiplyExact：超大时长会先抛 ArithmeticException，
		// 消息里既没有配置键、也不是「invalid configuration」口径
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getHttp().setSocketTimeout(Duration.ofSeconds(Long.MAX_VALUE / 2));

		properties.afterPropertiesSet();
	}

	@Test
	void illegalCacheProviderIsRejectedAtStartup() {
		// provider 拼错时 local/redis 两组 Bean 的条件都不成立，使用方只会看到「没有 RedisConnectionFactory」
		// 这条与根因无关的消息；取值本身应该在启动期就拦住
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("rediss");

		assertThatThrownBy(properties::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.provider");
	}

	@Test
	void nullCacheProviderIsRejectedAtStartup() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider(null);

		assertThatThrownBy(properties::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.provider");
	}

	@Test
	void cacheProviderAcceptsAnyLetterCase() {
		// @ConditionalOnProperty 的 havingValue 比较忽略大小写（实测 REDIS/Local 都能命中对应 Bean），
		// 校验必须同口径，否则会拒掉本来可用的配置
		for (String provider : new String[] {"local", "LOCAL", "Local", "redis", "REDIS", "Redis"}) {
			FeignAuthProperties properties = new FeignAuthProperties();
			properties.getCache().setProvider(provider);
			properties.afterPropertiesSet();
		}
	}

	@Test
	void tokenNumericBoundsAreValidatedPerService() {
		assertThatThrownBy(propertiesWithAuth(auth -> auth.setExpireAheadSeconds(-1))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.expire-ahead-seconds");
		assertThatThrownBy(propertiesWithAuth(auth -> auth.setTokenExpiresInSeconds(0L))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.token-expires-in-seconds");
	}

	@Test
	void nonHttpExpiredTokenStatusIsRejectedWhenOnlyHttpCodesAreUsed() {
		// 未配置 response-status-field 时列表只会与 HTTP 码比较，范围外的值必然是笔误
		assertThatThrownBy(propertiesWithAuth(auth -> auth.getExpiredTokenStatuses().add(4010))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.expired-token-statuses");
	}

	@Test
	void businessStatusCodeIsAllowedTogetherWithResponseStatusField() {
		// 业务状态码（如 10001）是 response-status-field 的正常用法，不得被判为非法配置
		propertiesWithAuth(auth -> {
			auth.setResponseStatusField("code");
			auth.getExpiredTokenStatuses().add(10001);
		}).afterPropertiesSet();
	}

	@Test
	void nullEntryInExpiredTokenStatusesIsAlwaysRejected() {
		assertThatThrownBy(propertiesWithAuth(auth -> auth.getExpiredTokenStatuses().add(null))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.expired-token-statuses");
	}

	@Test
	void redisKeyPrefixMustNotBeNull() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("redis");
		properties.getCache().getRedis().setKeyPrefix(null);
		assertThatThrownBy(properties::afterPropertiesSet).hasMessageContaining("feign-auth.cache.redis.key-prefix");
	}

	@Test
	void redisLockSettingsAreValidatedAtStartup() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("redis");
		FeignAuthProperties.Redis redis = properties.getCache().getRedis();
		redis.setLockMaxRetries(-1);
		assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.redis.lock-max-retries");

		redis.setLockMaxRetries(0);
		redis.setLockTtlSeconds(0L);
		assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.redis.lock-ttl-seconds");

		redis.setLockTtlSeconds(1L);
		properties.afterPropertiesSet();
	}

	@Test
	void redisLockWaitTimeoutMustBePositive() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("redis");
		properties.getCache().getRedis().setLockWaitTimeout(null);
		assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.redis.lock-wait-timeout");

		properties.getCache().getRedis().setLockWaitTimeout(Duration.ZERO);
		assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.cache.redis.lock-wait-timeout");

		properties.getCache().getRedis().setLockWaitTimeout(Duration.ofMillis(1L));
		properties.afterPropertiesSet();
	}

	@Test
	void invalidRedisSettingsAreIgnoredWhenProviderIsLocal() {
		// local 模式下 Redis 配置不会被任何 Bean 读取，写错也不该拦住启动
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("local");
		FeignAuthProperties.Redis redis = properties.getCache().getRedis();
		redis.setKeyPrefix(null);
		redis.setLockMaxRetries(-1);
		redis.setLockTtlSeconds(0L);
		redis.setLockWaitTimeout(null);

		properties.afterPropertiesSet();
	}

	@Test
	void servicesWithoutUsableAuthAreNotRejectedAtStartup() {
		// 单个服务的 auth 缺失/非法仍由 P1-b 在请求期快速失败，启动校验不接管这层语义。
		// base-url 是匹配的前提，缺失会在启动期就拦住（见 baseUrl 相关用例）
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("blank", null);
		FeignAuthProperties.Service withoutAuth = new FeignAuthProperties.Service();
		withoutAuth.setBaseUrl("https://api.example.com");
		withoutAuth.setAuth(null);
		properties.getServices().put("legacy", withoutAuth);

		properties.afterPropertiesSet();
	}

	@Test
	void baseUrlThatCanNeverMatchIsRejectedAtStartup() {
		// 请求侧比较的是 authority（scheme://host:port），下列三种 base-url 永远匹配不到任何请求。
		// 与 cache.provider 同一处理口径：启动期就点名配置键，而不是让使用方去猜
		assertThatThrownBy(propertiesWithBaseUrl(null)::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.base-url")
				.hasMessageContaining("must not be blank");

		assertThatThrownBy(propertiesWithBaseUrl("api.example.com")::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.base-url")
				.hasMessageContaining("must be an absolute URL with scheme and host");

		assertThatThrownBy(propertiesWithBaseUrl("ftp://api.example.com")::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.base-url")
				.hasMessageContaining("must use http or https");
	}

	@Test
	void usableBaseUrlPassesStartupValidation() {
		propertiesWithBaseUrl("https://api.example.com/v1").afterPropertiesSet();
	}

	@Test
	void serviceNameContainingColonIsRejectedAtStartup() {
		// 服务名是令牌缓存键与锁键的前缀定界符（serviceName + ":" + clientId）：
		// 允许冒号时，服务 a 的客户端 b:c 与服务 a:b 的客户端 c 会拼出同一个键，令牌可跨服务串用
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("https://api.example.com");
		properties.getServices().put("order:read", service);

		assertThatThrownBy(properties::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order:read")
				.hasMessageContaining("must not contain ':'");
	}

	@Test
	void baseUrlValueIsEchoedInTheException() {
		// 配置值原样回显，使用方要能拿它和自己的配置文件逐字对照
		assertThatThrownBy(propertiesWithBaseUrl("ftp://user:secret-value@api.example.com")::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.base-url=ftp://user:secret-value@api.example.com");
	}

	private static FeignAuthProperties propertiesWithBaseUrl(String baseUrl) {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(baseUrl);
		properties.getServices().put("order", service);
		return properties;
	}

	private static FeignAuthProperties propertiesWithAuth(
			java.util.function.Consumer<FeignAuthProperties.Auth> customizer) {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		customizer.accept(auth);
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("https://api.example.com");
		service.setAuth(auth);
		properties.getServices().put("order", service);
		return properties;
	}

	@Test
	void configTreeKeepsDefaultsWhenExplicitlySetToNull() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setCache(null);
		properties.setHttp(null);

		assertThat(properties.getCache()).isNotNull();
		assertThat(properties.getHttp()).isNotNull();
		assertThat(properties.isFailOnNoMatch()).isTrue();

		// 置空后的配置树仍要能过启动校验（校验路径直接读 getCache()/getHttp()）
		properties.afterPropertiesSet();

		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		cache.setRedis(null);
		assertThat(cache.getRedis().getKeyPrefix()).isEqualTo("feign-auth:");
	}

	@Test
	void illegalClientAuthenticationIsRejectedAtStartup() {
		// 拼错时取号会静默退回默认认证方式，使用方以为切换成功却毫无提示
		assertThatThrownBy(propertiesWithAuth(auth -> auth.setClientAuthentication("secret-basic"))::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.auth.client-authentication");

		assertThatThrownBy(propertiesWithAuth(auth -> auth.setClientAuthentication(null))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.client-authentication");
	}

	@Test
	void clientAuthenticationAcceptsItsThreeValuesInAnyLetterCase() {
		for (String mode : new String[] {"auto", "AUTO", "basic", "Basic", "parameters", "PARAMETERS"}) {
			propertiesWithAuth(auth -> auth.setClientAuthentication(mode)).afterPropertiesSet();
		}
	}

	@Test
	void lockLeaseShorterThanTheWorstCaseTokenRequestIsWarned() {
		// Redis 锁是一次性租期：取号耗时超过租期时锁在回调中途到期，
		// 别的实例能拿到锁并重复取一次号——令牌端点流量翻倍
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("redis");
		properties.getHttp().setSocketTimeout(Duration.ofSeconds(60));

		LogCaptures logs = LogCaptures.attach(FeignAuthProperties.class);
		try {
			properties.afterPropertiesSet();

			assertThat(logs.contains(Level.WARN, "feign-auth.cache.redis.lock-ttl-seconds")).isTrue();
			assertThat(logs.contains(Level.WARN, "socket-timeout")).isTrue();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void defaultLockLeaseCoversTheWorstCaseTokenRequest() {
		// 默认配置：5 + 5 + 10 = 20s 的最坏耗时，小于 30s 的租期
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("redis");

		LogCaptures logs = LogCaptures.attach(FeignAuthProperties.class);
		try {
			properties.afterPropertiesSet();

			assertThat(logs.count(Level.WARN)).isZero();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void localCacheProviderDoesNotWarnAboutTheLockLease() {
		// 本地锁没有租期（ReentrantLock 持有到回调结束），不检查租期这一项；
		// 最坏耗时超出本地锁等待预算是另一条独立的 WARN，不属于租期检查
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getCache().setProvider("local");
		properties.getHttp().setSocketTimeout(Duration.ofSeconds(60));

		LogCaptures logs = LogCaptures.attach(FeignAuthProperties.class);
		try {
			properties.afterPropertiesSet();

			assertThat(logs.contains(Level.WARN, "lock-ttl-seconds")).isFalse();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void localLockWaitShorterThanTheWorstCaseTokenRequestIsWarned() {
		// 本地锁等待固定 10s：默认 5 + 5 + 10 = 20s 的最坏取号耗时超出预算，
		// 慢取号期间同键的并发调用会等锁超时而失败
		FeignAuthProperties properties = new FeignAuthProperties();

		LogCaptures logs = LogCaptures.attach(FeignAuthProperties.class);
		try {
			properties.afterPropertiesSet();

			assertThat(logs.contains(Level.WARN, "local lock wait")).isTrue();
			assertThat(logs.contains(Level.WARN, "feign-auth.http")).isTrue();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void httpTimeoutsWithinTheLocalLockWaitBudgetDoNotWarn() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getHttp().setConnectTimeout(Duration.ofSeconds(2));
		properties.getHttp().setConnectionRequestTimeout(Duration.ofSeconds(2));
		properties.getHttp().setSocketTimeout(Duration.ofSeconds(3));

		LogCaptures logs = LogCaptures.attach(FeignAuthProperties.class);
		try {
			properties.afterPropertiesSet();

			assertThat(logs.count(Level.WARN)).isZero();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void blankPathPrefixEntriesAreRejectedAtStartup() {
		// 空白前缀 normalize 后落进 "/" 兜底分支：一条笔误的空串会让该凭证悄悄匹配所有路径
		assertThatThrownBy(propertiesWithAuth(auth -> auth.getPathPrefixes().add(" "))::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.auth.path-prefixes")
				.hasMessageContaining("must not contain blank entries");

		assertThatThrownBy(propertiesWithAuth(auth -> auth.getPathPrefixes().add(""))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.path-prefixes");

		assertThatThrownBy(propertiesWithAuth(auth -> auth.getPathPrefixes().add(null))::afterPropertiesSet)
				.hasMessageContaining("feign-auth.services.order.auth.path-prefixes");
	}

	@Test
	void blankClientPathPrefixEntryNamesTheClientIndex() {
		assertThatThrownBy(propertiesWithAuth(auth -> {
			FeignAuthProperties.Client client = new FeignAuthProperties.Client();
			client.setId("c1");
			client.setSecret("s1");
			client.getPathPrefixes().add("/api/orders");
			client.getPathPrefixes().add(" ");
			auth.getClients().add(client);
		})::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.auth.clients[0].path-prefixes");
	}

	@ParameterizedTest
	@ValueSource(strings = {"?tenant=orders", "/?tenant=orders", "//"})
	void pathPrefixWithoutPathSegmentIsRejectedAtStartup(String prefix) {
		assertThatThrownBy(propertiesWithAuth(auth -> auth.getPathPrefixes().add(prefix))::afterPropertiesSet)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("feign-auth.services.order.auth.path-prefixes")
				.hasMessageContaining("must contain a path segment");
	}

	@Test
	void rootPathPrefixIsStillTheDocumentedCatchAll() {
		propertiesWithAuth(auth -> auth.getPathPrefixes().add("/")).afterPropertiesSet();
	}

}
