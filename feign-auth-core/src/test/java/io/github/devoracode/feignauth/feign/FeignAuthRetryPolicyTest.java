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

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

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

		@RequestLine("POST /catalog/queries/run")
		String catalogQuery();

		@RequestLine("POST /payments/queries/run")
		String paymentQuery();

	}

	@Test
	void writeIsNotRetriedAfterAnIoFailure() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, defaultRetryProperties());

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void readCanRetryOncePerCallWithTheDefaultServicePolicy() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, defaultRetryProperties());

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(2);
		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(4);
	}

	@Test
	void unmatchedServiceUsesTheBuiltInDefaultPolicy() {
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, new FeignAuthProperties());

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(2);
	}

	@Test
	void postQueryCanRetryWhenItsServicePathIsConfigured() {
		FeignAuthProperties properties = defaultRetryProperties(retry ->
				retry.getPathPrefixes().put("POST", Collections.singletonList("/queries")));
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::query).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(2);
		assertThatThrownBy(orders::query).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(4);
	}

	@Test
	void postPathRuleStopsAtPathSegmentBoundaries() {
		FeignAuthProperties properties = defaultRetryProperties(retry ->
				retry.getPathPrefixes().put("POST", Collections.singletonList("/queries")));
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::queryAdmin).isInstanceOf(RetryableException.class)
				.hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void configuredMethodCanRetryWithoutAPathRule() {
		FeignAuthProperties properties = defaultRetryProperties(retry ->
				retry.setAlwaysRetryMethods(Arrays.asList("GET", "HEAD", "OPTIONS", "POST")));
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::create).isInstanceOf(RetryableException.class).hasCauseInstanceOf(IOException.class);
		assertThat(attempts.get()).isEqualTo(2);
	}

	@Test
	void neverRetryStrategyPreventsReadReplay() {
		FeignAuthProperties properties = defaultRetryProperties(retry ->
				retry.setStrategy(FeignAuthProperties.Retry.Strategy.NEVER_RETRY));
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void defaultStrategyUsesConfiguredAttemptCount() {
		FeignAuthProperties properties = defaultRetryProperties(retry -> {
			retry.setMaxAttempts(3);
			retry.setInitialBackoff(Duration.ofMillis(1));
			retry.setMaxBackoff(Duration.ofMillis(1));
		});
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(3);
	}

	@Test
	void transportFailuresCanBeExcludedFromReplay() {
		FeignAuthProperties properties = defaultRetryProperties(retry ->
				retry.getRetryOn().setTransportError(false));
		AtomicInteger attempts = new AtomicInteger();
		Orders orders = transportFailureClient(attempts, properties);

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class);
		assertThat(attempts.get()).isEqualTo(1);
	}

	@Test
	void pathRulesAreScopedToTheResolvedService() {
		FeignAuthProperties properties = retryProperties(service -> {
			service.getRetry().getPathPrefixes().put("POST", Collections.singletonList("/catalog"));
			service.getAuth().setPathPrefixes(Collections.singletonList("/catalog"));
		});
		FeignAuthProperties.Service payment = apiKeyService();
		payment.getAuth().setPathPrefixes(Collections.singletonList("/payments"));
		properties.getServices().put("payment", payment);
		SafeMethodRetryer retryer = new SafeMethodRetryer(new ServiceMatcher(properties));

		AtomicInteger catalogAttempts = new AtomicInteger();
		Orders catalog = transportFailureClient(catalogAttempts, retryer);
		assertThatThrownBy(catalog::catalogQuery).isInstanceOf(RetryableException.class);
		assertThat(catalogAttempts.get()).isEqualTo(2);

		AtomicInteger paymentAttempts = new AtomicInteger();
		Orders paymentOrders = transportFailureClient(paymentAttempts, retryer);
		assertThatThrownBy(paymentOrders::paymentQuery).isInstanceOf(RetryableException.class);
		assertThat(paymentAttempts.get()).isEqualTo(1);
	}

	@Test
	void expiredGetTokenCanBeExcludedFromReplay() {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(BASE_URL);
		service.getAuth().setType("oauth2");
		service.getAuth().setClients(Collections.singletonList(new FeignAuthProperties.Client()));
		service.getRetry().getRetryOn().setTokenExpired(false);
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
				.retryer(new SafeMethodRetryer(matcher))
				.client((request, options) -> {
					attempts.incrementAndGet();
					return Response.builder().request(request).status(401).headers(Collections.emptyMap()).build();
				})
				.target(Orders.class, BASE_URL);

		assertThatThrownBy(orders::list).isInstanceOf(RetryableException.class)
				.hasMessageContaining("cache evicted");
		assertThat(attempts.get()).isEqualTo(1);
		verify(tokenFetcher).invalidateToken("catalog", "/orders", "test-token");
	}

	private static FeignAuthProperties defaultRetryProperties() {
		return retryProperties(service -> {
		});
	}

	private static FeignAuthProperties defaultRetryProperties(Consumer<FeignAuthProperties.Retry> customizer) {
		return retryProperties(service -> customizer.accept(service.getRetry()));
	}

	private static FeignAuthProperties retryProperties(Consumer<FeignAuthProperties.Service> customizer) {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Service service = apiKeyService();
		customizer.accept(service);
		properties.getServices().put("catalog", service);
		return properties;
	}

	private static FeignAuthProperties.Service apiKeyService() {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(BASE_URL);
		service.getAuth().setType("api-key");
		service.getAuth().setValue("test-key");
		return service;
	}

	private static Orders transportFailureClient(AtomicInteger attempts, FeignAuthProperties properties) {
		return transportFailureClient(attempts, new SafeMethodRetryer(new ServiceMatcher(properties)));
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
