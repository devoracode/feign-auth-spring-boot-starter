package io.github.devoracode.feignauth.feign;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Client;
import feign.Feign;
import feign.Request;
import feign.RequestLine;
import feign.Response;
import feign.Retryer;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.header.HeaderCustomizer;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.header.RequestContext;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.oauth2.OAuth2ClientMatcher;
import io.github.devoracode.feignauth.oauth2.OAuth2TokenRequestClient;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider;
import io.github.devoracode.feignauth.oauth2.store.LocalTokenStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FeignAuthEffectiveTargetTest {

    private static final String CATALOG_URL = "https://catalog.example.test";

    private static final String REGIONAL_URL = "https://regional.example.test:8443";

    interface Orders {

        @RequestLine("GET /orders")
        String list();

        @RequestLine("GET /orders")
        String listAt(URI endpoint);

    }

    @Test
    void runtimeUriUsesCredentialsForTheConfiguredDestination() {
        FeignAuthProperties properties = catalogProperties();
        properties.getServices().put("regional", apiKeyService(REGIONAL_URL, "X-Regional-Key", "regional-test-key"));
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(properties, new HeaderManager()))
            .client((request, options) -> {
                assertThat(request.url()).isEqualTo(REGIONAL_URL + "/v2/orders");
                assertThat(request.headers()).doesNotContainKey("X-Catalog-Key");
                assertThat(request.headers().get("X-Regional-Key")).containsExactly("regional-test-key");
                return response(request, 200);
            })
            .target(Orders.class, CATALOG_URL);

        assertThat(orders.listAt(URI.create(REGIONAL_URL + "/v2"))).isEqualTo("ok");
    }

    @Test
    void runtimeUriWithoutMatchingConfigurationIsNotSentByDefault() {
        Client transport = mock(Client.class);
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(catalogProperties(), new HeaderManager()))
            .client(transport)
            .target(Orders.class, CATALOG_URL);

        assertThatThrownBy(() -> orders.listAt(URI.create(REGIONAL_URL)))
            .isInstanceOf(FeignAuthConfigurationException.class)
            .hasMessageContaining("no service config matched for baseUrl=" + REGIONAL_URL);
        verifyNoInteractions(transport);
    }

    @Test
    void unmatchedRequestListsConfiguredServicesInSortedOrder() {
        FeignAuthProperties properties = new FeignAuthProperties();
        // 故意乱序插入：清单必须按服务名排序，同一份配置的报错文本才稳定可比对
        properties.getServices().put("zeta", apiKeyService("https://zeta.example.test", "X-Key", "z"));
        properties.getServices().put("alpha", apiKeyService("https://alpha.example.test", "X-Key", "a"));

        Client transport = mock(Client.class);
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(properties, new HeaderManager()))
            .client(transport)
            .target(Orders.class, CATALOG_URL);

        assertThatThrownBy(() -> orders.list())
            .isInstanceOf(FeignAuthConfigurationException.class)
            .hasMessageContaining("configured services: [alpha -> https://alpha.example.test,"
                + " zeta -> https://zeta.example.test]");
        verifyNoInteractions(transport);
    }

    @Test
    void sameAuthorityRequestOutsideTheBasePathIsNotSentByDefault() {
        FeignAuthProperties properties = catalogProperties();
        properties.getServices().get("catalog").setBaseUrl(CATALOG_URL + "/v1");
        Client transport = mock(Client.class);
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(properties, new HeaderManager()))
            .client(transport)
            .target(Orders.class, CATALOG_URL + "/v1");

        assertThatThrownBy(() -> orders.listAt(URI.create(CATALOG_URL + "/v2")))
            .isInstanceOf(FeignAuthConfigurationException.class)
            .hasMessageContaining("path=/v2/orders");
        verifyNoInteractions(transport);
    }

    @Test
    void allowingUnmatchedRequestsDoesNotSendScopedCredentialsOutsideTheBasePath() {
        FeignAuthProperties properties = catalogProperties();
        properties.getServices().get("catalog").setBaseUrl(CATALOG_URL + "/v1");
        properties.setFailOnNoMatch(false);
        List<Request> requests = new ArrayList<>();
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(properties, new HeaderManager()))
            .client((request, options) -> {
                requests.add(request);
                return response(request, 200);
            })
            .target(Orders.class, CATALOG_URL + "/v1");

        assertThat(orders.list()).isEqualTo("ok");
        assertThat(orders.listAt(URI.create(CATALOG_URL + "/v2"))).isEqualTo("ok");
        assertThat(requests).extracting(Request::url)
            .containsExactly(CATALOG_URL + "/v1/orders", CATALOG_URL + "/v2/orders");
        assertThat(requests.get(0).headers().get("X-Catalog-Key")).containsExactly("catalog-test-key");
        assertThat(requests.get(1).headers()).doesNotContainKey("X-Catalog-Key");
    }

    @Test
    void oauth2ExpiryRetryUsesTheSameRouteAndOnlyTheRefreshedToken() {
        FeignAuthProperties.Client credentials = new FeignAuthProperties.Client();
        credentials.setPathPrefixes(Collections.singletonList("/gateway/orders"));
        FeignAuthProperties.Service service = new FeignAuthProperties.Service();
        service.setBaseUrl(CATALOG_URL);
        service.getAuth().setType("oauth2");
        service.getAuth().setClients(Collections.singletonList(credentials));
        FeignAuthProperties properties = new FeignAuthProperties();
        properties.getServices().put("catalog", service);

        TokenFetcher tokenFetcher = mock(TokenFetcher.class);
        when(tokenFetcher.getToken("catalog", "/gateway/orders")).thenReturn("initial-token", "refreshed-token");
        when(tokenFetcher.invalidateToken("catalog", "/gateway/orders")).thenReturn(true);
        ServiceMatcher matcher = new ServiceMatcher(properties);
        List<Request> requests = new ArrayList<>();
        Orders orders = Feign.builder()
            .requestInterceptor(new FeignAuthRequestInterceptor(matcher, tokenFetcher, new HeaderManager(), properties))
            .errorDecoder(new FeignAuthErrorDecoder(matcher, tokenFetcher, new ObjectMapper()))
            .retryer(new Retryer.Default(1, 1, 2))
            .client((request, options) -> {
                requests.add(request);
                return response(request, requests.size() == 1 ? 401 : 200);
            })
            .target(Orders.class, CATALOG_URL + "/gateway");

        assertThat(orders.list()).isEqualTo("ok");
        assertThat(requests).extracting(Request::url)
            .containsExactly(CATALOG_URL + "/gateway/orders", CATALOG_URL + "/gateway/orders");
        assertThat(requests.get(0).headers().get("x-token")).containsExactly("initial-token");
        assertThat(requests.get(1).headers().get("x-token")).containsExactly("refreshed-token");
    }

    @Test
    void scopedOAuth2RetryRefreshesOnlyTheClientMatchingTheRelativePath() {
        FeignAuthProperties.Client ordersClient = new FeignAuthProperties.Client();
        ordersClient.setId("orders");
        ordersClient.setPathPrefixes(Collections.singletonList("/orders"));
        FeignAuthProperties.Client defaultClient = new FeignAuthProperties.Client();
        defaultClient.setId("default");
        FeignAuthProperties.Service service = new FeignAuthProperties.Service();
        service.setBaseUrl(CATALOG_URL + "/api//v1/");
        service.getAuth().setType("oauth2");
        service.getAuth().setClients(Arrays.asList(defaultClient, ordersClient));
        FeignAuthProperties properties = new FeignAuthProperties();
        properties.getServices().put("catalog", service);

        LocalTokenStore tokenStore = new LocalTokenStore();
        tokenStore.put("catalog:default", token("default-token"));
        tokenStore.put("catalog:orders", token("orders-initial"));
        OAuth2TokenRequestClient tokenEndpoint = mock(OAuth2TokenRequestClient.class);
        when(tokenEndpoint.requestToken("catalog", service, ordersClient)).thenReturn(token("orders-refreshed"));
        TokenFetcher tokenFetcher = new TokenFetcher(properties, new OAuth2ClientMatcher(), tokenEndpoint,
            tokenStore, new LocalLockProvider());
        ServiceMatcher matcher = new ServiceMatcher(properties);
        List<Request> requests = new ArrayList<>();
        Orders orders = Feign.builder()
            .requestInterceptor(new FeignAuthRequestInterceptor(matcher, tokenFetcher, new HeaderManager(), properties))
            .errorDecoder(new FeignAuthErrorDecoder(matcher, tokenFetcher, new ObjectMapper()))
            .retryer(new SafeMethodRetryer())
            .client((request, options) -> {
                requests.add(request);
                return response(request, requests.size() == 1 ? 401 : 200);
            })
            .target(Orders.class, CATALOG_URL + "/api/v1");

        assertThat(orders.list()).isEqualTo("ok");
        String requestUrl = CATALOG_URL + "/api/v1/orders";
        assertThat(requests).extracting(Request::url).containsExactly(requestUrl, requestUrl);
        assertThat(requests.get(0).headers().get("x-token")).containsExactly("orders-initial");
        assertThat(requests.get(1).headers().get("x-token")).containsExactly("orders-refreshed");
        assertThat(tokenStore.get("catalog:default").getAccessToken()).isEqualTo("default-token");
    }

    @Test
    void retryToAnUnmatchedDestinationClearsOnlyThePreviouslyInjectedHeaders() {
        FeignAuthProperties properties = catalogProperties();
        properties.setFailOnNoMatch(false);
        properties.getServices().get("catalog").getAuth().getRequestHeaders().put("X-Static", "static-test-value");
        HeaderManager headerManager = new HeaderManager(Collections.singletonList(new HeaderCustomizer() {

            @Override
            public boolean supports(String serviceName, FeignAuthProperties.Service service) {
                return "catalog".equals(serviceName);
            }

            @Override
            public void customize(RequestContext context, HttpHeaders headers) {
                headers.set("X-Dynamic", "dynamic-test-value");
            }

        }));
        AtomicInteger attempts = new AtomicInteger();
        List<Request> requests = new ArrayList<>();
        Orders orders = Feign.builder()
            .requestInterceptor(template -> {
                if (attempts.getAndIncrement() == 0) {
                    template.header("X-Request-Id", "test-id");
                } else {
                    template.target(REGIONAL_URL);
                }
            })
            .requestInterceptor(interceptor(properties, headerManager))
            .retryer(new Retryer.Default(1, 1, 2))
            .client((request, options) -> {
                requests.add(request);
                if (requests.size() == 1) {
                    throw new IOException("simulated transport failure");
                }
                return response(request, 200);
            })
            .target(Orders.class, CATALOG_URL);

        assertThat(orders.list()).isEqualTo("ok");
        assertThat(requests).extracting(Request::url)
            .containsExactly(CATALOG_URL + "/orders", REGIONAL_URL + "/orders");
        assertThat(requests.get(0).headers()).containsKeys("X-Catalog-Key", "X-Static", "X-Dynamic");
        assertThat(requests.get(1).headers()).doesNotContainKeys("X-Catalog-Key", "X-Static", "X-Dynamic");
        assertThat(requests.get(1).headers().get("X-Request-Id")).containsExactly("test-id");
    }

    @Test
    void destinationChangesDuringHeaderCustomizationPreventSending() {
        Client transport = mock(Client.class);
        HeaderManager headerManager = new HeaderManager(Collections.singletonList(new HeaderCustomizer() {

            @Override
            public boolean supports(String serviceName, FeignAuthProperties.Service service) {
                return true;
            }

            @Override
            public void customize(RequestContext context, HttpHeaders headers) {
                context.getTemplate().uri("/other-route");
            }

        }));
        Orders orders = Feign.builder()
            .requestInterceptor(interceptor(catalogProperties(), headerManager))
            .client(transport)
            .target(Orders.class, CATALOG_URL);

        assertThatThrownBy(orders::list)
            .isInstanceOf(FeignAuthConfigurationException.class)
            .hasMessageContaining("request destination changed during header customization");
        verifyNoInteractions(transport);
    }

    private static FeignAuthProperties catalogProperties() {
        FeignAuthProperties properties = new FeignAuthProperties();
        properties.getServices().put("catalog", apiKeyService(CATALOG_URL, "X-Catalog-Key", "catalog-test-key"));
        return properties;
    }

    private static FeignAuthProperties.Service apiKeyService(String baseUrl, String header, String value) {
        FeignAuthProperties.Service service = new FeignAuthProperties.Service();
        service.setBaseUrl(baseUrl);
        service.getAuth().setType("api-key");
        service.getAuth().setHeaderName(header);
        service.getAuth().setValue(value);
        return service;
    }

    private static FeignAuthRequestInterceptor interceptor(FeignAuthProperties properties, HeaderManager headerManager) {
        return new FeignAuthRequestInterceptor(new ServiceMatcher(properties), null, headerManager, properties);
    }

    private static Response response(Request request, int status) {
        return Response.builder().request(request).status(status).headers(Collections.emptyMap())
            .body("ok", StandardCharsets.UTF_8).build();
    }

    private static OAuth2AccessToken token(String value) {
        OAuth2AccessToken token = new OAuth2AccessToken();
        token.setAccessToken(value);
        token.setExpireAt(System.currentTimeMillis() + 60_000L);
        return token;
    }

}
