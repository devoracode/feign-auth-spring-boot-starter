package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.compat.client.CatalogClient;
import io.github.devoracode.feignauth.compat.client.LegacyClient;
import io.github.devoracode.feignauth.compat.client.NestedClient;
import io.github.devoracode.feignauth.compat.client.OrderClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.compat.support.MockPlatform.Captured;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OAuth2 各类 IdP 协议与 Header 注入场景。
 *
 * @author devoracode
 */
class OAuth2ScenariosTest extends AbstractCompatTest {

	@Autowired
	private OrderClient orderClient;

	@Autowired
	private CatalogClient catalogClient;

	@Autowired
	private LegacyClient legacyClient;

	@Autowired
	private NestedClient nestedClient;

	@Test
	void orderTokenAndStaticAndDynamicHeadersAreInjected() {
		assertThat(this.orderClient.items()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("order")).isEqualTo(1);
		assertThat(MockPlatform.businessCalls("order")).isEqualTo(1);
		Captured request = MockPlatform.businessRequests("order").get(0);
		assertThat(request.method()).isEqualTo("GET");
		assertThat(request.path()).isEqualTo("/order/items");
		assertThat(request.header("Authorization")).isEqualTo("Bearer order-token-0");
		// 静态 request-headers
		assertThat(request.header("X-App-Id")).isEqualTo("order-portal");
		// HeaderCustomizer 动态注入
		assertThat(request.header("X-Signature")).isEqualTo("sig:GET:/order/items");
		assertThat(request.header("X-Trace-Id")).isEqualTo("trace-123");
	}

	@Test
	void tokenIsCachedAcrossCalls() {
		assertThat(this.orderClient.items()).isEqualTo("ok");
		assertThat(this.orderClient.items()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("order")).isEqualTo(1);
		assertThat(MockPlatform.businessCalls("order")).isEqualTo(2);
	}

	@Test
	void catalogRoutesClientsByPathWithFormBodyAndCustomFields() {
		assertThat(this.catalogClient.event()).isEqualTo("ok");
		assertThat(this.catalogClient.telemetry()).isEqualTo("ok");
		assertThat(this.catalogClient.fallback()).isEqualTo("ok");

		assertThat(MockPlatform.tokenCalls("catalog")).isEqualTo(3);
		assertThat(MockPlatform.businessCalls("catalog")).isEqualTo(3);
		assertThat(MockPlatform.businessRequests("catalog").get(0).header("x-token")).isEqualTo("catalog-event");
		assertThat(MockPlatform.businessRequests("catalog").get(1).header("x-token")).isEqualTo("catalog-telemetry");
		assertThat(MockPlatform.businessRequests("catalog").get(2).header("x-token")).isEqualTo("catalog-default");

		// 表单编码 + request-fields 自定义字段名（appId/appSecret）+ 取号动态头
		Captured eventToken = MockPlatform.tokenRequests("catalog").get(0);
		assertThat(eventToken.header("Content-Type")).startsWith("application/x-www-form-urlencoded");
		assertThat(eventToken.body()).contains("appId=event", "appSecret=event-secret");
		assertThat(eventToken.header("X-App-Id")).isEqualTo("event");
	}

	@Test
	void legacyIdpUsesGetWithCredentialsInQuery() {
		assertThat(this.legacyClient.data()).isEqualTo("ok");

		Captured tokenRequest = MockPlatform.tokenRequests("legacy").get(0);
		assertThat(tokenRequest.method()).isEqualTo("GET");
		assertThat(tokenRequest.query()).contains("client_id=legacy-client", "client_secret=legacy-secret");
		assertThat(MockPlatform.businessRequests("legacy").get(0).header("x-token")).isEqualTo("legacy-token");
	}

	@Test
	void nestedTokenFieldAndBasicAuthenticationAreSupported() {
		assertThat(this.nestedClient.data()).isEqualTo("ok");

		String credentials = Base64.getEncoder()
				.encodeToString("nested-client:nested-secret".getBytes(StandardCharsets.UTF_8));
		assertThat(MockPlatform.tokenRequests("nested").get(0).header("Authorization"))
				.isEqualTo("Basic " + credentials);
		// token-field: data.accessToken 从嵌套 JSON 中取值
		assertThat(MockPlatform.businessRequests("nested").get(0).header("x-token")).isEqualTo("nested-token");
	}

}
