package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.compat.app.CompatApplication;
import io.github.devoracode.feignauth.compat.client.OrderClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.lock.RedisLockProvider;
import io.github.devoracode.feignauth.oauth2.store.RedisTokenStore;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Redis 共享缓存场景：只有指定了真实 Redis 端口（CI 里的服务容器）才运行。
 *
 * <pre>
 * mvn -pl feign-auth-test-boot2 test "-Dfeign-auth.test.redis-port=16399"
 * </pre>
 *
 * @author devoracode
 */
@EnabledIfSystemProperty(named = RedisScenariosTest.REDIS_PORT_PROPERTY, matches = ".+")
@SpringBootTest(classes = CompatApplication.class, properties = {
		"feign-auth.cache.provider=redis",
		"feign-auth.cache.redis.key-prefix=feign-auth-compat:",
})
class RedisScenariosTest {

	static final String REDIS_PORT_PROPERTY = "feign-auth.test.redis-port";

	private static final String TOKEN_KEY = "feign-auth-compat:token:order:order-client";

	private static final String LOCK_KEY = "feign-auth-compat:lock:order:order-client";

	private static final String COOLDOWN_KEY =
			"feign-auth-compat:eviction-cooldown:{feign-auth-compat:token:order:order-client}:order:order-client";

	@Autowired
	private OrderClient orderClient;

	@Autowired
	private TokenStore tokenStore;

	@Autowired
	private LockProvider lockProvider;

	@Autowired
	private StringRedisTemplate redis;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("compat.origin", MockPlatform::origin);
		String port = System.getProperty(REDIS_PORT_PROPERTY);
		registry.add("spring.redis.host", () -> "127.0.0.1");
		registry.add("spring.redis.port", () -> port);
		// Boot 3 的连接键
		registry.add("spring.data.redis.host", () -> "127.0.0.1");
		registry.add("spring.data.redis.port", () -> port);
	}

	@BeforeEach
	void resetState() {
		MockPlatform.reset();
		this.redis.delete(Arrays.asList(TOKEN_KEY, LOCK_KEY, COOLDOWN_KEY));
	}

	@AfterEach
	void cleanUp() {
		this.redis.delete(Arrays.asList(TOKEN_KEY, LOCK_KEY, COOLDOWN_KEY));
	}

	@Test
	void redisProviderSharesTokenAndReleasesLock() {
		assertThat(this.tokenStore).isExactlyInstanceOf(RedisTokenStore.class);
		assertThat(this.lockProvider).isExactlyInstanceOf(RedisLockProvider.class);

		assertThat(this.orderClient.items()).isEqualTo("ok");
		assertThat(this.orderClient.items()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("order")).isEqualTo(1);
		assertThat(this.redis.opsForValue().get(TOKEN_KEY)).contains("order-token-0");
		assertThat(this.redis.getExpire(TOKEN_KEY, TimeUnit.SECONDS)).isPositive();
		assertThat(this.redis.hasKey(LOCK_KEY)).isFalse();
	}

}
