package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.compat.client.ConsoleClient;
import io.github.devoracode.feignauth.compat.client.PartnerApiClient;
import io.github.devoracode.feignauth.compat.client.PartnerPublicClient;
import io.github.devoracode.feignauth.compat.client.UnmatchedClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * API Key、同 host 路由（最长前缀 + 兜底 + 混合认证）与未匹配快速失败。
 *
 * @author devoracode
 */
class ApiKeyAndRoutingScenariosTest extends AbstractCompatTest {

	@Autowired
	private ConsoleClient consoleClient;

	@Autowired
	private PartnerPublicClient partnerPublicClient;

	@Autowired
	private PartnerApiClient partnerApiClient;

	@Autowired
	private UnmatchedClient unmatchedClient;

	@Test
	void apiKeyUsesPrefixAndFallsBackByPath() {
		assertThat(this.consoleClient.orders()).isEqualTo("ok");
		assertThat(this.consoleClient.other()).isEqualTo("ok");

		assertThat(MockPlatform.businessRequests("console").get(0).header("X-Api-Key")).isEqualTo("Key sk-orders");
		assertThat(MockPlatform.businessRequests("console").get(1).header("X-Api-Key")).isEqualTo("sk-default");
	}

	@Test
	void sameHostCanMixApiKeyAndOauth2() {
		assertThat(this.partnerPublicClient.ping()).isEqualTo("ok");
		assertThat(this.partnerApiClient.data()).isEqualTo("ok");

		assertThat(MockPlatform.businessRequests("partner-public").get(0).header("X-Api-Key")).isEqualTo("sk-public");
		assertThat(MockPlatform.businessRequests("partner-api").get(0).header("x-token")).isEqualTo("partner-token");
	}

	@Test
	void unmatchedTargetFailsFastWithoutSendingTheRequest() {
		assertThatThrownBy(this.unmatchedClient::echo)
				.isInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("no service config matched");
		assertThat(MockPlatform.businessCalls("unmatched")).isZero();
	}

}
