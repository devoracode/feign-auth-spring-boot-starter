package io.github.devoracode.feignauth.compat;

import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.compat.app.CompatApplication;
import io.github.devoracode.feignauth.compat.client.OrderClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(classes = CompatApplication.class,
		properties = "feign-auth.services.order.retry.strategy=NEVER_RETRY")
@Import(ServiceRetryStrategyScenariosTest.GlobalRetryerConfiguration.class)
class ServiceRetryStrategyScenariosTest extends AbstractCompatTest {

	@Autowired
	private OrderClient orderClient;

	@Test
	void neverRetryStrategyPreventsGetReplay() {
		assertThat(this.orderClient.items()).isEqualTo("ok");
		MockPlatform.revokeOrderToken();

		assertThatThrownBy(this.orderClient::items).isInstanceOf(RetryableException.class);

		assertThat(MockPlatform.tokenCalls("order")).isEqualTo(1);
		assertThat(MockPlatform.businessCalls("order")).isEqualTo(2);
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class GlobalRetryerConfiguration {

		@Bean
		Retryer applicationWideRetryer() {
			return new Retryer.Default(1, 1, 2);
		}

	}

}
