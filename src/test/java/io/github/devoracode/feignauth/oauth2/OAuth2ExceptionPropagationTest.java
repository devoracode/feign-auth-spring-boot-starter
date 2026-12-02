package io.github.devoracode.feignauth.oauth2;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Client;
import feign.Feign;
import feign.RequestLine;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.feign.FeignAuthRequestInterceptor;
import io.github.devoracode.feignauth.feign.LogCaptures;
import io.github.devoracode.feignauth.feign.ServiceMatcher;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider;
import io.github.devoracode.feignauth.oauth2.store.LocalTokenStore;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OAuth2ExceptionPropagationTest {

	private static final String BASE_URL = "https://orders.example.test";

	private final ObjectMapper mapper = new ObjectMapper();
	private final HeaderManager headers = new HeaderManager();
	private final CloseableHttpClient tokenTransport = mock(CloseableHttpClient.class);
	private final Client businessTransport = mock(Client.class);
	private final OAuth2TokenRequestClient tokenClient = new OAuth2TokenRequestClient(
			new OAuth2TokenResponseParser(this.mapper), this.headers, this.mapper, this.tokenTransport);

	@AfterEach
	void closeTokenClientAndCheckThatNoBusinessRequestWasSent() throws IOException {
		this.tokenClient.close();
		verifyNoInteractions(this.businessTransport);
	}

	@Test
	void missingTokenUrlReachesTheCallerAsAConfigurationError() {
		Orders orders = ordersClient(null, new LocalTokenStore());

		assertThatThrownBy(orders::list).isExactlyInstanceOf(FeignAuthConfigurationException.class)
				.hasMessageContaining("token-url is required").hasNoCause();
		verifyNoInteractions(this.tokenTransport);
	}

	@Test
	void tokenEndpointTimeoutReportsOnlyItsTypeToFeignAndLogs() throws IOException {
		SocketTimeoutException timeout = new SocketTimeoutException("simulated token endpoint timeout");
		when(this.tokenTransport.execute(any(HttpUriRequest.class))).thenThrow(timeout);
		Orders orders = ordersClient(BASE_URL + "/token", new LocalTokenStore());

		LogCaptures logs = LogCaptures.attach(FeignAuthRequestInterceptor.class);
		try {
			assertThatThrownBy(orders::list).isExactlyInstanceOf(FeignAuthTokenException.class)
					.hasMessage("Token request failed: SocketTimeoutException")
					.hasCauseInstanceOf(SocketTimeoutException.class)
					.satisfies(ex -> assertThat(ex.getCause().getMessage())
							.isEqualTo(SocketTimeoutException.class.getName()));
			assertThat(logs.contains(Level.ERROR, "Token request failed: SocketTimeoutException")).isTrue();
			assertThat(logs.contains(Level.ERROR, timeout.getMessage())).isFalse();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void cacheReadFailureBeforeTheLockIsWrappedByTokenFetcher() {
		TokenStore store = mock(TokenStore.class);
		RedisConnectionFailureException cacheError = new RedisConnectionFailureException("simulated cache failure");
		when(store.get("orders:default")).thenThrow(cacheError);
		Orders orders = ordersClient(BASE_URL + "/token", store);

		FeignAuthTokenException failure = assertThrows(FeignAuthTokenException.class, orders::list);

		assertThat(failure).hasMessageContaining("token cache read failed")
				.hasMessageContaining("service='orders'")
				.hasMessageContaining("clientId='default'");
		assertThat(failure.getCause()).isSameAs(cacheError);
		verifyNoInteractions(this.tokenTransport);
	}

	@Test
	void cacheReadFailureInsideTheLockIsNotWrappedAgain() {
		TokenStore store = mock(TokenStore.class);
		RedisConnectionFailureException cacheError = new RedisConnectionFailureException("simulated cache failure");
		when(store.get("orders:default")).thenReturn(null).thenThrow(cacheError);
		Orders orders = ordersClient(BASE_URL + "/token", store);

		FeignAuthTokenException failure = assertThrows(FeignAuthTokenException.class, orders::list);

		assertThat(failure).hasMessageContaining("token cache read failed")
				.hasMessageNotContaining("Error executing with lock for key");
		assertThat(failure.getCause()).isSameAs(cacheError);
		verifyNoInteractions(this.tokenTransport);
	}

	private Orders ordersClient(String tokenUrl, TokenStore store) {
		FeignAuthProperties properties = new FeignAuthProperties();
		FeignAuthProperties.Client credentials = new FeignAuthProperties.Client();
		credentials.setId("default");
		credentials.setSecret("test-secret");
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl(BASE_URL);
		service.getAuth().setType("oauth2");
		service.getAuth().setTokenUrl(tokenUrl);
		service.getAuth().setClients(Collections.singletonList(credentials));
		properties.getServices().put("orders", service);
		TokenFetcher fetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), this.tokenClient,
				store, new LocalLockProvider());
		return Feign.builder().client(this.businessTransport)
				.requestInterceptor(new FeignAuthRequestInterceptor(new ServiceMatcher(properties), fetcher,
						this.headers, properties))
				.target(Orders.class, BASE_URL);
	}

	interface Orders {

		@RequestLine("GET /orders")
		String list();
	}

}
