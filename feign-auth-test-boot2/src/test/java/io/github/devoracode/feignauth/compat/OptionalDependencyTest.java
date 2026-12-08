package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.store.LocalTokenStore;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisOperations;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * spring-data-redis 是 optional 依赖：classpath 上完全没有它时，本地缓存照常工作。
 *
 * <p>本模块为了跑 Redis 场景在 test scope 引入了 data-redis，这里用 {@link FilteredClassLoader}
 * 模拟真实使用方未引入该依赖的情况。
 *
 * @author devoracode
 */
class OptionalDependencyTest {

	@Test
	void startsWithLocalCacheWhenDataRedisIsAbsent() {
		new ApplicationContextRunner()
				.withClassLoader(new FilteredClassLoader(RedisConnectionFactory.class, RedisOperations.class))
				.withUserConfiguration(TestApplication.class)
				.run(context -> {
					assertThat(context).hasNotFailed();
					assertThat(context.getBean(TokenStore.class)).isExactlyInstanceOf(LocalTokenStore.class);
					assertThat(context.getBean(LockProvider.class)).isExactlyInstanceOf(LocalLockProvider.class);
					assertThat(context).doesNotHaveBean("redisTokenStore");
					assertThat(context).doesNotHaveBean("redisLockProvider");
				});
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	static class TestApplication {

	}

}
