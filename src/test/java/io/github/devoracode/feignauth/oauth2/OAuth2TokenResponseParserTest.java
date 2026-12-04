package io.github.devoracode.feignauth.oauth2;

import ch.qos.logback.classic.Level;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.feign.LogCaptures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuth2TokenResponseParserTest {

	private final OAuth2TokenResponseParser parser = new OAuth2TokenResponseParser();

	@Test
	void usesConfiguredTokenExpiresInSecondsWhenSet() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":3600}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, 1800L);

		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(1730000L, 1800000L);
	}

	@Test
	void findsExpiresInAtRootWhenNotConfigured() {
		String body = "{\"access_token\":\"token-value\",\"expiresIn\":900}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(840000L, 900000L);
	}

	@Test
	void findsExpiresInInNestedObjectWithinThreeLevels() {
		String body = "{\"result\":{\"payload\":{\"expire_in\":1200}},\"access_token\":\"token-value\"}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 0L, null, null);

		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(1190000L, 1200000L);
	}

	@Test
	void prefersShallowerExpiresInFieldWhenSearchingLayerByLayer() {
		String body = "{\"data\":{\"expires_in\":300},\"result\":{\"expires_in\":600},\"access_token\":\"token-value\"}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 0L, null, null);

		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(290000L, 300000L);
	}

	@Test
	void doesNotSearchBeyondThreeLevels() {
		String body = "{\"l1\":{\"l2\":{\"l3\":{\"l4\":{\"expires_in\":500}}}},\"access_token\":\"token-value\"}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 0L, null, null);

		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(7190000L, 7200000L);
	}

	@Test
	void keepsTtlAtTheOneSecondFloorForTenSecondToken() {
		// 寿命 10 秒时下限为 10/10 = 1 秒：提前刷新窗口再大也只能压到 1 秒
		String body = "{\"access_token\":\"token-value\",\"expires_in\":10}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(1L);
		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(0L, 1000L);
	}

	@Test
	void clampsTtlToOneTenthOfLifetimeWhenExpireAheadSecondsEqualsExpiresIn() {
		// 寿命 60 秒、提前窗口 60 秒：原本 TTL 塌缩到 1 秒，现抬到寿命的 1/10
		String body = "{\"access_token\":\"token-value\",\"expires_in\":60}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(6L);
	}

	@Test
	void handlesMinimumExpiresIn() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":1}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(1L);
		long ttlMillis = accessToken.getExpireAt() - System.currentTimeMillis();
		assertThat(ttlMillis).isBetween(0L, 1000L);
	}

	@Test
	void keepsRefreshWindowWithinNineTenthsOfLifetime() {
		// 提前窗口吃掉 9/10 有效期：TTL 正好等于下限，不被抬也不被压
		String body = "{\"access_token\":\"token-value\",\"expires_in\":1000}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 900L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(100L);
	}

	@Test
	void leavesTtlUntouchedWhenRefreshWindowIsReasonable() {
		// 常规配置：TTL = 有效期 - 提前窗口，下限不参与
		String body = "{\"access_token\":\"token-value\",\"expires_in\":3600}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(3540L);
	}

	@Test
	void warnsOnceWhenExpireAheadSecondsExceedsTokenLifetime() {
		LogCaptures logs = LogCaptures.attach(OAuth2TokenResponseParser.class);
		try {
			String body = "{\"access_token\":\"token-value\",\"expires_in\":60}";
			this.parser.parse(200, body, 60L, null, null);
			this.parser.parse(200, body, 60L, null, null);

			assertThat(logs.count(Level.WARN)).isEqualTo(1L);
			assertThat(logs.contains(Level.WARN,
					"feign-auth.services.<name>.auth.expire-ahead-seconds")).isTrue();
			assertThat(logs.contains(Level.WARN, "value=60s")).isTrue();
			assertThat(logs.contains(Level.WARN, "expiresIn=60s")).isTrue();
			assertThat(logs.contains(Level.WARN, "effective cache TTL=6s")).isTrue();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void doesNotWarnWhenExpireAheadSecondsFitsTokenLifetime() {
		LogCaptures logs = LogCaptures.attach(OAuth2TokenResponseParser.class);
		try {
			String body = "{\"access_token\":\"token-value\",\"expires_in\":3600}";
			this.parser.parse(200, body, 60L, null, null);

			assertThat(logs.count(Level.WARN)).isZero();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	void clampsHugeExpiresInToOneDayCap() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":9223372036854775807}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(86400L);
		assertThat(accessToken.getExpireAt()).isGreaterThan(System.currentTimeMillis());
	}

	@Test
	void clampsHugeConfiguredExpiresInSecondsToDailyCap() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":3600}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, Long.MAX_VALUE);

		assertThat(accessToken.getTtl()).isEqualTo(86400L);
		assertThat(accessToken.getExpireAt()).isGreaterThan(System.currentTimeMillis());
	}

	@Test
	void clampsMultiDayExpiresInToDailyCap() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":172800}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(86400L);
	}

	@Test
	void keepsExpiresInAtExactlyOneDayUnclamped() {
		String body = "{\"access_token\":\"token-value\",\"expires_in\":86400}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 0L, null, null);

		assertThat(accessToken.getTtl()).isEqualTo(86400L);
	}

	@Test
	void tokenFieldResolvesSingleSegmentAtRoot() {
		// 只写一层时点分路径等价于根字段查找，命中的是 token-field 而不是默认字段表
		String body = "{\"token\":\"token-value\"}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, "token", 3600L);

		assertThat(accessToken.getAccessToken()).isEqualTo("token-value");
	}

	@Test
	void tokenFieldResolvesNestedDottedPathWithoutDepthLimit() {
		// 点分路径逐段下钻，没有 expires_in 那样的三层搜索上限
		String body = "{\"a\":{\"b\":{\"c\":{\"d\":{\"token\":\"token-value\"}}}}}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, "a.b.c.d.token", 3600L);

		assertThat(accessToken.getAccessToken()).isEqualTo("token-value");
	}

	@Test
	void tokenFieldAcceptsNumericLeafAsText() {
		// 既有口径：叶节点是数字也按 asText() 取用，不视为「找不到」
		String body = "{\"data\":{\"token\":123456}}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, "data.token", 3600L);

		assertThat(accessToken.getAccessToken()).isEqualTo("123456");
	}

	@Test
	void tokenFieldIsTrimmedForLookupButReportedVerbatim() {
		// 查找用 trim 后的路径，异常文案保留配置原值，便于定位写错的那条 token-field
		String body = "{\"data\":{\"token\":\"token-value\"}}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, "  data.token  ", 3600L);
		assertThat(accessToken.getAccessToken()).isEqualTo("token-value");

		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":{}}", 60L, "  data.token  ", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field '  data.token  ' not found or blank in response");
	}

	@Test
	void blankTokenFieldUsesDefaultTokenFieldSearch() {
		// 只填空白等于没填，仍走 access_token/accessToken/token 的默认顺序
		String body = "{\"accessToken\":\"token-value\"}";
		OAuth2AccessToken accessToken = this.parser.parse(200, body, 60L, "   ", 3600L);

		assertThat(accessToken.getAccessToken()).isEqualTo("token-value");
	}

	@ParameterizedTest
	@ValueSource(strings = {"\"   \"", "null", "true", "false"})
	void invalidExplicitTokenFieldNeverFallsBackToDefaultFields(String invalidValue) {
		// 配了 token-field 却没命中就报错，退回默认字段会静默拿到另一个令牌
		String body = "{\"access_token\":\"other-token\",\"data\":{\"token\":" + invalidValue + "}}";

		assertThatThrownBy(() -> this.parser.parse(200, body, 60L, "data.token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.token' not found or blank in response");
	}

	@Test
	void tokenFieldThroughNonObjectSegmentIsRejected() {
		// 中间段是标量或数组都无从下钻；下标写法 data[0] 也只是个找不到的键名
		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":\"not-an-object\"}", 60L, "data.token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.token' not found or blank in response");
		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":[{\"token\":\"t\"}]}", 60L, "data.token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.token' not found or blank in response");
		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":[{\"token\":\"t\"}]}", 60L, "data[0].token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data[0].token' not found or blank in response");
	}

	@Test
	void tokenFieldRejectsMissingAndObjectLeaves() {
		// 缺叶与叶是对象都归为同一条文案；「叶是空白串」那一半在上一条用例里已覆盖
		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":{\"other\":\"t\"}}", 60L, "data.token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.token' not found or blank in response");
		assertThatThrownBy(() -> this.parser.parse(200, "{\"data\":{\"token\":{\"t\":\"v\"}}}", 60L, "data.token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.token' not found or blank in response");
	}

	@Test
	void trailingDotInTokenFieldResolvesToParentObject() {
		// String.split 会丢掉尾部空段，"data." 实际只按 "data" 解析，取到的是对象而非令牌
		String body = "{\"data\":{\"token\":\"token-value\"}}";

		assertThatThrownBy(() -> this.parser.parse(200, body, 60L, "data.", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'data.' not found or blank in response");
	}

	@Test
	void tokenFieldOnArrayRootIsRejected() {
		// 响应体是数组根时点分路径第一步就下不去
		assertThatThrownBy(() -> this.parser.parse(200, "[{\"token\":\"t\"}]", 60L, "token", 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field 'token' not found or blank in response");
	}

	@ParameterizedTest
	@ValueSource(strings = {"null", "true", "false"})
	void defaultTokenFieldsSkipNullAndBooleanValues(String invalidValue) {
		String body = "{\"access_token\":" + invalidValue + ",\"accessToken\":\"second-token\",\"token\":\"third-token\"}";

		assertThat(this.parser.parse(200, body, 60L, null, null).getAccessToken()).isEqualTo("second-token");
	}

	@Test
	void defaultTokenFieldsAcceptNumericTokenBeforeLaterAliases() {
		String body = "{\"access_token\":123456,\"accessToken\":\"other-token\"}";

		assertThat(this.parser.parse(200, body, 60L, null, null).getAccessToken()).isEqualTo("123456");
	}

	@Test
	void tokenFieldsKeepQuotedValuesThatLookLikeJsonLiterals() {
		String body = "{\"access_token\":null,\"accessToken\":false,\"token\":\"true\",\"data\":{\"token\":\"false\"}}";

		assertThat(this.parser.parse(200, body, 60L, null, null).getAccessToken()).isEqualTo("true");
		assertThat(this.parser.parse(200, body, 60L, "data.token", null).getAccessToken()).isEqualTo("false");
	}

	@ParameterizedTest
	@ValueSource(strings = {"{}", "{\"access_token\":null,\"accessToken\":true,\"token\":false}"})
	void defaultTokenFieldFailureKeepsItsOwnMessage(String body) {
		// 未配 token-field 时的失败文案不带字段名，与点分路径那条区分开
		assertThatThrownBy(() -> this.parser.parse(200, body, 60L, null, 3600L))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token field not found in response");
	}

	@Test
	void non2xxReportsStandardErrorWithoutItsDescription() {
		String body = "{\"error\":\"invalid_client\",\"error_description\":\"client_secret is expired\"}";

		assertThatThrownBy(() -> this.parser.parse(401, body, 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token request failed: 401, error=invalid_client")
				.hasNoCause();
	}

	@ParameterizedTest
	@ValueSource(strings = {"<html>gateway blew up</html>", "{\"error\":\"provider-detail\"}"})
	void non2xxOmitsRawBodyAndUnknownErrorCodes(String body) {
		assertThatThrownBy(() -> this.parser.parse(502, body, 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token request failed: 502")
				.hasNoCause();
	}

	@Test
	void malformedSuccessfulResponseOmitsParserMessageAndCause() {
		assertThatThrownBy(() -> this.parser.parse(200, "{\"access_token\":responseMarker}", 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Parse token response failed: JsonParseException")
				.hasNoCause();
	}

	@Test
	void emptySuccessfulResponseReportsEmptyBodyInsteadOfNullPointer() {
		// 网关或 IdP 偶发返回 200 空正文：readTree 返回 null，不能落到 firstTokenValue 的 NPE
		assertThatThrownBy(() -> this.parser.parse(200, "", 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token response body is empty")
				.hasNoCause();

		assertThatThrownBy(() -> this.parser.parse(200, "   ", 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token response body is empty");

		assertThatThrownBy(() -> this.parser.parse(200, null, 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Token response body is empty");
	}

	@Test
	void non2xxWithoutBodyStillReportsStatus() {
		assertThatThrownBy(() -> this.parser.parse(403, null, 60L, null, null))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("403");
	}

}
