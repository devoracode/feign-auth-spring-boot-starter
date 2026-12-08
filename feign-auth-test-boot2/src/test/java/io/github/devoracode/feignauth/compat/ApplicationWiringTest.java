package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.compat.client.ConsoleClient;
import io.github.devoracode.feignauth.compat.client.OrderClient;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.store.LocalTokenStore;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 装配层面的断言：版本基线、默认本地缓存与 Feign 客户端可用。
 *
 * @author devoracode
 */
class ApplicationWiringTest extends AbstractCompatTest {

	@Autowired
	private ApplicationContext context;

	@Autowired
	private OrderClient orderClient;

	@Autowired
	private ConsoleClient consoleClient;

	@Test
	void runsOnConfiguredBootVersionAndBindsAllExampleServices() {
		// 子模块自己的 BOM 覆盖父 POM 的编译基线；CI 矩阵通过 -Dboot.version 传入期望值
		assertThat(SpringBootVersion.getVersion()).isEqualTo(System.getProperty("boot.version", "2.7.18"));
		FeignAuthProperties properties = this.context.getBean(FeignAuthProperties.class);
		assertThat(properties.getServices()).containsKeys("order", "catalog", "legacy", "nested",
				"biz", "slow", "write", "cooldown", "console-orders", "console-default",
				"partner-public", "partner-api");
	}

	@Test
	void starterDefaultsToLocalCacheAndLock() {
		assertThat(this.context.getBean(TokenStore.class)).isExactlyInstanceOf(LocalTokenStore.class);
		assertThat(this.context.getBean(LockProvider.class)).isExactlyInstanceOf(LocalLockProvider.class);
		assertThat(this.context.getBeanNamesForType(TokenFetcher.class)).hasSize(1);
		assertThat(this.context.containsBean("redisTokenStore")).isFalse();
		assertThat(this.context.containsBean("redisLockProvider")).isFalse();
	}

	@Test
	void feignClientsAreCreatedAsSpringBeans() {
		assertThat(this.orderClient).isNotNull();
		assertThat(this.consoleClient).isNotNull();
	}

}
