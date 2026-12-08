package io.github.devoracode.feignauth.exception;

import feign.FeignException;
import feign.Request;
import feign.RequestTemplate;
import feign.Response;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.feign.FeignAuthErrorDecoder;
import io.github.devoracode.feignauth.feign.ServiceMatcher;
import io.github.devoracode.feignauth.oauth2.OAuth2TokenResponseParser;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 远端错误的异常契约：必须仍是 {@link FeignException}，且能取到状态码、请求与正文。
 *
 * <p>使用方普遍写 {@code catch (FeignException e)}、{@code @ExceptionHandler(FeignException.class)}
 * 并按 {@code e.status()} 分支处理；Starter 换成自有的异常类型会让这些代码全部失效。
 */
class FeignAuthTokenExceptionContractTest {

	@Test
	void remoteFailureIsCatchableAsFeignException() {
		Exception exception = decodeRemoteFailure(404, "{\"msg\":\"not found\"}");

		assertThat(exception).isInstanceOf(FeignAuthTokenException.class);
		// 使用方既有的 catch (FeignException) / @ExceptionHandler(FeignException.class) 仍然接得住
		assertThat(exception).isInstanceOf(FeignException.class);
	}

	@Test
	void remoteFailureCarriesStatusRequestAndBody() {
		FeignException exception = (FeignException) decodeRemoteFailure(404, "{\"msg\":\"not found\"}");

		assertThat(exception.status()).isEqualTo(404);
		assertThat(exception.request()).isNotNull();
		assertThat(exception.contentUTF8()).contains("not found");
		// cause 仍是 Feign 按状态码构造的异常，既有读 getCause() 的代码不受影响
		assertThat(exception.getCause()).isInstanceOf(FeignException.class);
	}

	@Test
	void remoteFailureExposesTheBodyThroughEveryFeignAccessor() {
		FeignException exception = (FeignException) decodeRemoteFailure(404, "{\"msg\":\"not found\"}");

		// 正文由 starter 自己保存（Feign 两版的带正文构造器签名不同，只能用不带正文的那个），
		// 三个读取口必须给出一致的正文：父类的实现直接读它自己的私有字段，不会转调子类
		assertThat(exception.content()).isNotNull();
		assertThat(new String(exception.content(), StandardCharsets.UTF_8)).contains("not found");
		assertThat(exception.responseBody()).isPresent();
		assertThat(exception.responseBody().map(ByteBuffer::array).orElse(new byte[0]))
				.containsExactly(exception.content());
	}

	@Test
	void localFailureCarriesNoBody() {
		FeignAuthTokenException exception = new FeignAuthTokenException("Failed to acquire lock for key: x");

		// 没有 HTTP 响应就没有正文：三个读取口的口径与 Feign 自身保持一致
		assertThat(exception.content()).isNull();
		assertThat(exception.responseBody()).isEmpty();
		assertThat(exception.contentUTF8()).isEmpty();
	}

	@Test
	void tokenEndpointFailureCarriesItsStatus() {
		OAuth2TokenResponseParser parser = new OAuth2TokenResponseParser();

		// 取号端点返回 401：使用方可据此区分「凭证不对」与「对端故障」
		assertThatThrownBy(() -> parser.parse(401, "{\"error\":\"invalid_client\"}", 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasFieldOrPropertyWithValue("status", 401)
				.isInstanceOf(FeignException.class);
	}

	@Test
	void localFailuresCarryNoHttpStatus() {
		FeignAuthTokenException exception = new FeignAuthTokenException("Failed to acquire lock for key: x");

		// 没有 HTTP 响应时状态码取 -1，与 Feign 自身的 FeignException#errorExecuting 一致
		assertThat(exception.status()).isEqualTo(FeignAuthTokenException.NO_HTTP_STATUS);
		assertThat(exception).isInstanceOf(FeignException.class);
	}

	private static Exception decodeRemoteFailure(int status, String body) {
		FeignAuthProperties properties = new FeignAuthProperties();
		properties.setServices(new LinkedHashMap<>());
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("https://api.service-a.com");
		service.getAuth().setType("api-key");
		service.getAuth().setValue("k");
		properties.getServices().put("measure", service);

		TokenFetcher tokenFetcher = mock(TokenFetcher.class);
		FeignAuthErrorDecoder decoder = new FeignAuthErrorDecoder(new ServiceMatcher(properties), tokenFetcher);
		return decoder.decode("MeasureClient#getReading", response(status, body));
	}

	private static Response response(int status, String body) {
		Request request = Request.create(Request.HttpMethod.GET, "https://api.service-a.com/api/measure/read/1",
				Collections.<String, Collection<String>>emptyMap(), null, StandardCharsets.UTF_8, new RequestTemplate());
		return Response.builder()
				.status(status)
				.reason("test")
				.request(request)
				.headers(Collections.<String, Collection<String>>emptyMap())
				.body(body, StandardCharsets.UTF_8)
				.build();
	}

}
