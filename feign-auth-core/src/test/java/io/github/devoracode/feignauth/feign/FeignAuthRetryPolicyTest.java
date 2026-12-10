package io.github.devoracode.feignauth.feign;

import feign.Feign;
import feign.RequestLine;
import feign.Response;
import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.util.Arrays;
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

		@RequestLine("POST /queries/run")
		String query();

		@RequestLine("POST /queries-admin")
		String queryAdmin();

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
		when(tokenFetcher.invalidateToken("catalog", "/orders", "test-token"))
				.thenReturn(TokenFetcher.EvictionOutcome.EVICTED);
		ServiceMatcher matcher = new ServiceMatcher(properties);
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = Feign.builder()
				.requestInterceptor(new FeignAuthRequestInterceptor(matcher, tokenFetcher, new HeaderManager(), properties))
				.errorDecoder(new FeignAuthErrorDecoder(matcher, tokenFetcher))
				.retryer(new SafeMethodRetryer())
				.client((request, options) -> {
					attempts.incrementAndGet();
					return Response.builder().request(request).status(401).headers(Collections.emptyMap()).build();
				})
				.target(Orders.class, BASE_URL);

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasMessageContaining("cache evicted");
		assertThat(attempts.get()).isEqualTo(1);
		verify(tokenFetcher).invalidateToken("catalog", "/orders", "test-token");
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

	@Test
	void postQueryCanRetryOncePerCallWhenItsPathIsAllowlisted() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, "/queries");

		assertThatThrownBy(orders::query).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(2);
		assertThatThrownBy(orders::query).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(4);
	}

	@Test
	void postAllowlistStopsAtPathSegmentBoundaries() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, "/queries");

		assertThatThrownBy(orders::queryAdmin).isInstanceOf(RetryableException.class)
				.hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void explicitRootPostAllowlistEnablesEveryPost() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, "/");

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(2);
	}

	@Test
	@SuppressWarnings("unchecked")
	void configuredPostQueryPrefixesAreUsedByTheDefaultRetryer() {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.getRetry().setPostQueryPathPrefixes(Collections.singletonList("/queries"));
		FeignClientConfig config = new FeignClientConfig(
				new ServiceMatcher(properties),
				mock(ObjectProvider.class),
				new HeaderManager(),
				mock(ObjectProvider.class),
				properties);
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, config.feignAuthRetryer());

		assertThatThrownBy(orders::query).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(2);
	}

	private static Orders transportFailureClient(AtomicInteger attempts) {
		return transportFailureClient(attempts, new String[0]);
	}

	private static Orders transportFailureClient(AtomicInteger attempts, String... postQueryPathPrefixes) {
		return transportFailureClient(attempts, new SafeMethodRetryer(Arrays.asList(postQueryPathPrefixes)));
	}

	private static Orders transportFailureClient(AtomicInteger attempts, Retryer retryer) {
		return Feign.builder()
				.retryer(retryer)
				.client((request, options) -> {
					attempts.incrementAndGet();
					throw new IOException("simulated transport failure");
				})
				.target(Orders.class, BASE_URL);
	}

}
