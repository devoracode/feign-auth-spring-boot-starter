package io.github.devoracode.feignauth.compat;

import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.compat.client.BizClient;
import io.github.devoracode.feignauth.compat.client.CooldownClient;
import io.github.devoracode.feignauth.compat.client.OrderClient;
import io.github.devoracode.feignauth.compat.client.SlowClient;
import io.github.devoracode.feignauth.compat.client.WriteClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.compat.support.MockPlatform.Captured;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 令牌过期、重放策略、错误映射、并发与冷却场景。
 *
 * @author devoracode
 */
@Import(ResilienceScenariosTest.GlobalRetryerConfiguration.class)
class ResilienceScenariosTest extends AbstractCompatTest {

	@Autowired
	private OrderClient orderClient;

	@Autowired
	private WriteClient writeClient;

	@Autowired
	private BizClient bizClient;

	@Autowired
	private SlowClient slowClient;

	@Autowired
	private CooldownClient cooldownClient;

	@Test
	void expiredTokenIsRefreshedAndGetRequestIsReplayedDespiteGlobalRetryer() {
		assertThat(this.orderClient.items()).isEqualTo("ok");
		MockPlatform.revokeOrderToken();

		assertThat(this.orderClient.items()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("order")).isEqualTo(2);
		assertThat(MockPlatform.businessCalls("order")).isEqualTo(3);
		List<Captured> requests = MockPlatform.businessRequests("order");
		assertThat(requests.get(1).header("Authorization")).isEqualTo("Bearer order-token-0");
		assertThat(requests.get(2).header("Authorization")).isEqualTo("Bearer order-token-1");
	}

	@Test
	void expiredTokenOnWriteIsEvictedButRequestIsNotReplayed() {
		assertThat(this.writeClient.read()).isEqualTo("ok");
		MockPlatform.revokeWriteToken();

		assertThatThrownBy(this.writeClient::write).isInstanceOf(RetryableException.class);

		// 只发出第一次 POST：驱逐成功但写请求不重放，也不重新取号
		assertThat(MockPlatform.businessCalls("write")).isEqualTo(2);
		assertThat(MockPlatform.tokenCalls("write")).isEqualTo(1);

		// 下次调用重新取号
		assertThat(this.writeClient.read()).isEqualTo("ok");
		assertThat(MockPlatform.tokenCalls("write")).isEqualTo(2);
	}

	@Test
	void businessStatusInResponseBodyTriggersRefreshAndReplay() {
		assertThat(this.bizClient.data()).isEqualTo("ok");
		MockPlatform.revokeBizToken();

		assertThat(this.bizClient.data()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("biz")).isEqualTo(2);
		assertThat(MockPlatform.businessCalls("biz")).isEqualTo(3);
	}

	@Test
	void remoteFailuresSurfaceAsFeignAuthTokenExceptionWithRealStatus() {
		assertThat(this.orderClient.items()).isEqualTo("ok");

		assertThatThrownBy(this.orderClient::notFound)
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("service 'order' returned 404")
				.satisfies(ex -> assertThat(((FeignAuthTokenException) ex).status()).isEqualTo(404));

		assertThatThrownBy(this.orderClient::serverError)
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("service 'order' returned 500")
				.satisfies(ex -> assertThat(((FeignAuthTokenException) ex).status()).isEqualTo(500));
	}

	@Test
	void concurrentCallsFetchTheTokenOnlyOnce() throws Exception {
		int concurrency = 8;
		ExecutorService executor = Executors.newFixedThreadPool(concurrency);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<String>> futures = new ArrayList<>();
			for (int i = 0; i < concurrency; i++) {
				futures.add(executor.submit(() -> {
					start.await();
					return this.slowClient.data();
				}));
			}
			start.countDown();
			for (Future<String> future : futures) {
				assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo("ok");
			}
		}
		finally {
			executor.shutdownNow();
		}

		assertThat(MockPlatform.tokenCalls("slow")).isEqualTo(1);
		assertThat(MockPlatform.businessCalls("slow")).isEqualTo(concurrency);
	}

	@Test
	void evictionCooldownSuppressesASecondRefresh() {
		assertThat(this.cooldownClient.read()).isEqualTo("ok");
		MockPlatform.revokeCooldownToken();

		// 写请求：驱逐成功但不重放，冷却从此开始
		assertThatThrownBy(this.cooldownClient::write).isInstanceOf(RetryableException.class);
		assertThat(MockPlatform.tokenCalls("cooldown")).isEqualTo(1);

		// 新取到的令牌在发出前失效：401 命中冷却，不再清缓存、不再重放
		MockPlatform.revokeCooldownAfterNextFetch();

		// 冷却期内再次 401：不再清缓存、不再重放，直接明文失败
		assertThatThrownBy(this.cooldownClient::read)
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("cooldown");
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class GlobalRetryerConfiguration {

		@Bean
		Retryer applicationWideRetryer() {
			return Retryer.NEVER_RETRY;
		}
	}

}
