package io.github.devoracode.feignauth.feign;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.RequestLine;
import feign.Response;
import feign.RetryableException;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FeignAuthRetryPolicyTest {

	private static final String BASE_URL = "https://catalog.example.test";

	interface Orders {

		@RequestLine("GET /orders")
		String list();

		@RequestLine("POST /orders")
		String create();

	}

	@Test
	void expiredWriteTokenIsEvictedWithoutReplayingTheRequest() {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(BASE_URL);
		service.getAuth().setType("oauth2");
		service.getAuth().setClients(Collections.singletonList(new FeignAuthProperties.Client()));
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getServices().put("catalog", service);
		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		when(tokenFetcher.getToken("catalog", "/orders")).thenReturn("test-token");
		when(tokenFetcher.invalidateToken("catalog", "/orders")).thenReturn(true);
		ServiceMatcher matcher = new ServiceMatcher(properties);
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = Feign.builder()
				.requestInterceptor(new FeignAuthRequestInterceptor(matcher, tokenFetcher, new HeaderManager(), properties))
				.errorDecoder(new FeignAuthErrorDecoder(matcher, tokenFetcher, new ObjectMapper()))
				.retryer(new SafeMethodRetryer())
				.client((request, options) -> {
					attempts.incrementAndGet();
					return Response.builder().request(request).status(401).headers(Collections.emptyMap()).build();
				})
				.target(Orders.class, BASE_URL);

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasMessageContaining("cache evicted");
		assertThat(attempts.get()).isEqualTo(1);
		verify(tokenFetcher).invalidateToken("catalog", "/orders");
	}

	@Test
	void writeIsNotRetriedAfterAnIoFailure() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts);

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void readCanRetryOncePerCallAfterAnIoFailure() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts);

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(2);
		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(4);
	}

	private static Orders transportFailureClient(AtomicInteger attempts) {
		return Feign.builder()
				.retryer(new SafeMethodRetryer())
				.client((request, options) -> {
					attempts.incrementAndGet();
					throw new IOException("simulated transport failure");
				})
				.target(Orders.class, BASE_URL);
	}

}
