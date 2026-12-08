package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.compat.app.CompatApplication;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 所有兼容性场景测试的公共装配：启动真实 Spring Boot 应用，把 {@code compat.origin} 指向本模块的 mock 平台。
 *
 * <p>每个用例开始前清空 mock 平台的计数与本地令牌缓存，避免用例之间互相影响。
 *
 * @author devoracode
 */
@SpringBootTest(classes = CompatApplication.class)
abstract class AbstractCompatTest {

	private static final String[] CACHE_KEYS = {
			"order:order-client",
			"catalog:event",
			"catalog:telemetry",
			"catalog:default",
			"legacy:legacy-client",
			"nested:nested-client",
			"biz:biz-client",
			"slow:slow-client",
			"write:write-client",
			"cooldown:cooldown-client",
			"partner-api:partner-client",
	};

	@Autowired
	private TokenStore tokenStore;

	@DynamicPropertySource
	static void origin(DynamicPropertyRegistry registry) {
		registry.add("compat.origin", MockPlatform::origin);
	}

	@BeforeEach
	void resetState() {
		MockPlatform.reset();
		for (String key : CACHE_KEYS) {
			this.tokenStore.remove(key);
		}
	}

}
