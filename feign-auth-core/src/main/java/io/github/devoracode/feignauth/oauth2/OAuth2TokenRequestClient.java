package io.github.devoracode.feignauth.oauth2;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenResponseBodyReader.ResponseBody;
import io.github.devoracode.feignauth.support.HttpTimeouts;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpEntity;
import org.apache.http.ParseException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.springframework.http.HttpHeaders;
import org.springframework.util.Assert;

import java.io.EOFException;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 使用配置的 HTTP 方法与请求字段名执行 OAuth2 令牌请求。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Slf4j
public class OAuth2TokenRequestClient implements AutoCloseable {

	private static final String CLIENT_AUTHENTICATION_BASIC = "basic";

	private static final String CLIENT_AUTHENTICATION_PARAMETERS = "parameters";

	private final CloseableHttpClient httpClient;

	private final OAuth2TokenResponseParser responseParser;

	private final HeaderManager headerManager;

	private final TokenRequestContentTypeResolver contentTypeResolver;

	public OAuth2TokenRequestClient(OAuth2TokenResponseParser responseParser, HeaderManager headerManager,
			FeignAuthProperties.Http http) {
		Assert.notNull(responseParser, "responseParser must not be null");
		Assert.notNull(headerManager, "headerManager must not be null");
		Assert.notNull(http, "http must not be null");
		this.httpClient = createHttpClient(http);
		this.responseParser = responseParser;
		this.headerManager = headerManager;
		this.contentTypeResolver = new TokenRequestContentTypeResolver();
	}

	/** 测试缝：连接层可替换，用于验证响应关闭失败不会作废已解析的令牌。 */
	OAuth2TokenRequestClient(OAuth2TokenResponseParser responseParser, HeaderManager headerManager,
			CloseableHttpClient httpClient) {
		Assert.notNull(responseParser, "responseParser must not be null");
		Assert.notNull(headerManager, "headerManager must not be null");
		Assert.notNull(httpClient, "httpClient must not be null");
		this.httpClient = httpClient;
		this.responseParser = responseParser;
		this.headerManager = headerManager;
		this.contentTypeResolver = new TokenRequestContentTypeResolver();
	}

	/**
	 * 不查询缓存，为给定服务和客户端直接请求新的 OAuth2 访问令牌。
	 * <p>例：{@code OAuth2AccessToken token = tokenClient.requestToken("orders", service, client)}。
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 * @param client OAuth2 客户端凭证
	 * @return 装配完成的访问令牌
	 * @throws FeignAuthConfigurationException 端点、客户端凭证或请求格式配置非法
	 * @throws FeignAuthTokenException HTTP 请求失败或响应无法解析为有效令牌
	 */
	public OAuth2AccessToken requestToken(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Client client) {
		if (service == null) {
			throw new FeignAuthConfigurationException(
					"FeignAuth: service '" + serviceName + "' has no service config");
		}
		FeignAuthProperties.Auth auth = service.getAuth();
		if (auth == null) {
			throw new FeignAuthConfigurationException(
					"FeignAuth: service '" + serviceName + "' has no auth config");
		}
		if (StringUtils.isBlank(auth.getTokenUrl())) {
			throw new FeignAuthConfigurationException(
					"token-url is required for OAuth2 service baseUrl=" + service.getBaseUrl());
		}
		if (StringUtils.isBlank(client.getId()) || StringUtils.isBlank(client.getSecret())) {
			throw new FeignAuthConfigurationException(
					"OAuth2 client id and secret are required for service baseUrl=" + service.getBaseUrl());
		}
		Map<String, String> parameters = TokenRequestParameters.build(auth, client);
		String method = auth.getMethod() == null ? "post" : auth.getMethod().trim().toLowerCase(Locale.ROOT);
		boolean credentialsInParameters = credentialsInParameters(auth, method);
		if (credentialsInParameters && "get".equals(method)) {
			// 显式选择 parameters + GET 时 secret 会重新出现在 URL 中：提示凭据正在泄露，便于定位配置来源
			log.warn("FeignAuth: service '{}' puts credentials in query (parameters+get); prefer basic auth",
					serviceName);
		}
		if (!credentialsInParameters) {
			TokenRequestParameters.removeClientCredentials(auth, parameters);
		}
		if ("get".equals(method)) {
			return requestTokenByGet(serviceName, service, auth, client, parameters, credentialsInParameters);
		}
		if ("post".equals(method)) {
			return requestTokenByPost(serviceName, service, auth, client, parameters, credentialsInParameters);
		}
		throw new FeignAuthConfigurationException("Unsupported OAuth2 token method: " + auth.getMethod());
	}

	/** 将指定参数编码进查询串；按认证模式决定是否另加 Basic 头。 */
	private OAuth2AccessToken requestTokenByGet(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Auth auth, FeignAuthProperties.Client client, Map<String, String> parameters,
			boolean credentialsInParameters) {
		HttpHeaders headers = this.headerManager.buildTokenHeaders(serviceName, service, client, parameters);
		if (!credentialsInParameters) {
			applyClientSecretBasic(headers, client);
		}

		URI uri;
		try {
			URIBuilder builder = new URIBuilder(parseTokenUrl(serviceName, auth));
			parameters.forEach(builder::addParameter);
			uri = builder.build();
		}
		catch (URISyntaxException ignored) {
			throw new FeignAuthConfigurationException("Invalid token-url for service '" + serviceName + "'");
		}

		HttpGet request = new HttpGet(uri);
		copyHeaders(headers, request);
		return execute(request, auth);
	}

	/** 按 Content-Type 编码请求体；按认证模式决定是否另加 Basic 头。 */
	private OAuth2AccessToken requestTokenByPost(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Auth auth, FeignAuthProperties.Client client, Map<String, String> parameters,
			boolean credentialsInParameters) {
		HttpHeaders headers = this.headerManager.buildTokenHeaders(serviceName, service, client, parameters);
		if (!credentialsInParameters) {
			applyClientSecretBasic(headers, client);
		}

		ContentType contentType = this.contentTypeResolver.resolve(headers);

		HttpPost request = new HttpPost(parseTokenUrl(serviceName, auth));
		copyHeaders(headers, request);
		request.setEntity(this.contentTypeResolver.buildEntity(contentType, parameters));
		return execute(request, auth);
	}

	/**
	 * 判断客户端凭证是否以「参数」形式发送（GET 即 query string，POST 即请求体）。
	 *
	 * <p>默认 {@code auto}：GET 走 RFC 6749 §2.3.1 的 {@code client_secret_basic}——
	 * {@code client_secret} 出现在 URL 里会被代理、网关与服务端访问日志留存；POST 保持参数进请求体
	 * （{@code client_secret_post}）以兼容既有对接。取值大小写不敏感，未知取值按 {@code auto} 处理
	 * （配置路径上的笔误已由 {@link FeignAuthProperties} 启动期拦截）。
	 */
	private static boolean credentialsInParameters(FeignAuthProperties.Auth auth, String method) {
		String mode = StringUtils.trimToEmpty(auth.getClientAuthentication());
		if (CLIENT_AUTHENTICATION_BASIC.equalsIgnoreCase(mode)) {
			return false;
		}
		if (CLIENT_AUTHENTICATION_PARAMETERS.equalsIgnoreCase(mode)) {
			return true;
		}
		return !"get".equals(method);
	}

	/**
	 * RFC 6749 §2.3.1 的 client_secret_basic：client_id 与 client_secret 分别按
	 * application/x-www-form-urlencoded 和 UTF-8 编码，再以 id:secret 的形式 Base64。
	 * 使用方已在 token-request-headers / HeaderCustomizer 里配置了 Authorization 时以它为准，
	 * starter 不再代发凭证。
	 */
	private static void applyClientSecretBasic(HttpHeaders headers, FeignAuthProperties.Client client) {
		if (headers.containsKey(HttpHeaders.AUTHORIZATION)) {
			if (log.isDebugEnabled()) {
				log.debug("FeignAuth: token request has Authorization; credentials are not sent as params or Basic auth");
			}
			return;
		}
		headers.setBasicAuth(formEncode(client.getId()), formEncode(client.getSecret()),
				StandardCharsets.UTF_8);
	}

	/** RFC 6749 §2.3.1 要求客户端凭证先按 application/x-www-form-urlencoded 编码。 */
	private static String formEncode(String value) {
		try {
			return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
		}
		catch (UnsupportedEncodingException ex) {
			throw new IllegalStateException("UTF-8 charset is unavailable", ex);
		}
	}

	/**
	 * GET/POST 共用：POST 分支此前把原始字符串交给 HttpPost(String)，非法 URL 抛的是 URI.create 的
	 * IllegalArgumentException，消息里既没有配置键、也看不出问题出在 token-url。
	 */
	private URI parseTokenUrl(String serviceName, FeignAuthProperties.Auth auth) {
		URI uri;
		try {
			uri = new URI(auth.getTokenUrl().trim());
		}
		catch (URISyntaxException ignored) {
			throw new FeignAuthConfigurationException("Invalid token-url for service '" + serviceName + "'");
		}
		return uri;
	}

	/** 限量读取响应并交给解析器；请求失败不透传可能含凭证的底层消息，响应总会尝试关闭。 */
	private OAuth2AccessToken execute(HttpUriRequest request, FeignAuthProperties.Auth auth) {
		CloseableHttpResponse response = null;
		try {
			response = this.httpClient.execute(request);
			int statusCode = response.getStatusLine().getStatusCode();
			HttpEntity entity = response.getEntity();
			ResponseBody body = entity == null ? new ResponseBody(null, false)
					: TokenResponseBodyReader.readBody(entity.getContent(),
							TokenResponseBodyReader.resolveResponseCharset(entity));
			// 2xx 却超出上限的不可能是令牌响应，残缺 JSON 交给解析器只会得到对不上真实原因的报错
			if (body.isTruncated() && statusCode >= 200 && statusCode < 300) {
				throw new FeignAuthTokenException("Token response exceeds "
						+ TokenResponseBodyReader.MAX_RESPONSE_BODY_BYTES + " bytes, cannot be a valid token response");
			}
			return this.responseParser.parse(statusCode, body.getText(), auth.getExpireAheadSeconds(),
					auth.getTokenField(), auth.getTokenExpiresInSeconds());
		}
		catch (IOException | ParseException | IllegalArgumentException ex) {
			throw new FeignAuthTokenException("Token request failed: " + ex.getClass().getSimpleName(),
					redactedCause(ex));
		}
		finally {
			closeResponse(response);
		}
	}

	/** 构造不带原始消息的 cause，保留常见网络异常类型，避免 URL 或请求体中的凭证进入异常文本。 */
	private static Throwable redactedCause(Exception ex) {
		String message = ex.getClass().getName();
		if (ex instanceof SocketTimeoutException) {
			return new SocketTimeoutException(message);
		}
		if (ex instanceof EOFException) {
			return new EOFException(message);
		}
		if (ex instanceof ParseException) {
			return new ParseException(message);
		}
		if (ex instanceof IOException) {
			return new IOException(message);
		}
		return new IllegalArgumentException(message);
	}

	/**
	 * 归还连接失败不该改写取号结果：正文已交解析器时令牌是有效的，请求本身失败时主因也已经抛出，
	 * 这里只补一条 WARN，避免连接层的噪音盖掉真实原因。
	 */
	private static void closeResponse(CloseableHttpResponse response) {
		if (response == null) {
			return;
		}
		try {
			response.close();
		}
		catch (IOException ex) {
			log.warn("Failed to close token response: {}", ex.getClass().getSimpleName());
		}
	}

	/** 逐项传递多值请求头，保留每个配置或定制的值。 */
	private static void copyHeaders(HttpHeaders source, HttpUriRequest target) {
		source.forEach((name, values) -> {
			for (String value : values) {
				target.addHeader(name, value);
			}
		});
	}

	/**
	 * 关闭 HTTP 客户端及其连接池；Spring 管理的实例由容器在关闭时调用。
	 * <p>例：手工管理生命周期时，在最后一次请求完成后调用 {@code tokenClient.close()}。
	 * @throws IOException HTTP 客户端关闭失败
	 */
	@Override
	public void close() throws IOException {
		this.httpClient.close();
	}

	/** 创建带池化连接和有限超时的客户端，并禁止自动重试、携带凭证的重定向与 Cookie 管理。 */
	private static CloseableHttpClient createHttpClient(FeignAuthProperties.Http http) {
		PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
		connectionManager.setMaxTotal(http.getMaxTotal());
		connectionManager.setDefaultMaxPerRoute(http.getDefaultMaxPerRoute());

		RequestConfig requestConfig = RequestConfig.custom()
				.setConnectTimeout(HttpTimeouts.toMillis("feign-auth.http.connect-timeout", http.getConnectTimeout()))
				.setConnectionRequestTimeout(HttpTimeouts.toMillis(
						"feign-auth.http.connection-request-timeout", http.getConnectionRequestTimeout()))
				.setSocketTimeout(HttpTimeouts.toMillis("feign-auth.http.socket-timeout", http.getSocketTimeout()))
				.build();

		return HttpClientBuilder.create()
				.setConnectionManager(connectionManager)
				.setDefaultRequestConfig(requestConfig)
				.evictIdleConnections(30, TimeUnit.SECONDS)
				// 默认会对幂等 GET 静默重试，并跟随 3xx 把 client 凭证重放到 Location 指向的地址
				.disableAutomaticRetries()
				.disableRedirectHandling()
				// 默认 CookieStore 进程级共享：IdP 下发的 Cookie 会被重放进其他客户端的取号请求
				.disableCookieManagement()
				.build();
	}

}
