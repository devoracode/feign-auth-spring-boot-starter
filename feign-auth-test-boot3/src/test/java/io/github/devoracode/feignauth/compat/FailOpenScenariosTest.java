package io.github.devoracode.feignauth.compat;

import io.github.devoracode.feignauth.compat.app.CompatApplication;
import io.github.devoracode.feignauth.compat.client.UnmatchedClient;
import io.github.devoracode.feignauth.compat.support.MockPlatform;
import io.github.devoracode.feignauth.compat.support.MockPlatform.Captured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * fail-on-no-match=false：未匹配到服务时记 WARN 并放行，不带任何鉴权头。
 *
 * @author devoracode
 */
@SpringBootTest(classes = CompatApplication.class, properties = "feign-auth.fail-on-no-match=false")
class FailOpenScenariosTest {

	@Autowired
	private UnmatchedClient unmatchedClient;

	@DynamicPropertySource
	static void origin(DynamicPropertyRegistry registry) {
		registry.add("compat.origin", MockPlatform::origin);
	}

	@BeforeEach
	void resetState() {
		MockPlatform.reset();
	}

	@Test
	void unmatchedRequestIsSentWithoutAuthHeaders() {
		assertThat(this.unmatchedClient.echo()).isEqualTo("public");

		Captured request = MockPlatform.businessRequests("unmatched").get(0);
		assertThat(request.hasHeader("Authorization")).isFalse();
		assertThat(request.hasHeader("x-token")).isFalse();
		assertThat(request.hasHeader("X-Api-Key")).isFalse();
	}

}
