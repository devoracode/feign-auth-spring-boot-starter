package io.github.devoracode.feignauth.support;

import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonUtilsTest {

	@Test
	void roundTripsTokenWithoutTypeMetadata() {
		String json = JsonUtils.toJson(token());

		assertThat(json).doesNotContain("@class");
		assertThat(JsonUtils.fromJson(json, OAuth2AccessToken.class)).isEqualTo(token());
	}

	@Test
	void legacyTypedEntryIsStillReadable() {
		String legacy = "{\"@class\":\"io.github.devoracode.feignauth.oauth2.OAuth2AccessToken\","
				+ "\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":123}";

		assertThat(JsonUtils.fromJson(legacy, OAuth2AccessToken.class)).isEqualTo(token());
	}

	@Test
	void typeMetadataDoesNotDriveInstantiation() {
		ProbeBean.INSTANTIATED.set(false);
		String payload = "{\"@class\":\"" + ProbeBean.class.getName() + "\",\"flagged\":true}";

		// Redis 值可被第三方写入时，类型元数据不得决定实例化哪个类
		assertThatThrownBy(() -> JsonUtils.fromJson(payload, OAuth2AccessToken.class))
				.isInstanceOf(IllegalArgumentException.class);
		assertThat(ProbeBean.INSTANTIATED.get()).isFalse();
	}

	@Test
	void foreignJsonObjectIsRejectedInsteadOfReadAsEmptyToken() {
		// 其他业务写在同一 key 上的 JSON 对象必须报错（上层据此 WARN 删除），不能读成字段全空的令牌
		assertThatThrownBy(() -> JsonUtils.fromJson("{\"orderId\":\"A-1\"}", OAuth2AccessToken.class))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void badJsonIsRejected() {
		assertThatThrownBy(() -> JsonUtils.fromJson("not json", OAuth2AccessToken.class))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void nullAndEmptyInputReadAsNull() {
		assertThat(JsonUtils.fromJson(null, OAuth2AccessToken.class)).isNull();
		assertThat(JsonUtils.fromJson("", OAuth2AccessToken.class)).isNull();
		assertThat(JsonUtils.toJson(null)).isNull();
	}

	@Test
	void unserializableObjectRaisesIllegalArgument() {
		assertThatThrownBy(() -> JsonUtils.toJson(new Object()))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void worksForPojosOtherThanTheToken() {
		ProbeBean bean = new ProbeBean();
		bean.setFlagged(true);

		String json = JsonUtils.toJson(bean);
		ProbeBean restored = JsonUtils.fromJson(json, ProbeBean.class);

		assertThat(json).doesNotContain("@class");
		assertThat(restored.isFlagged()).isTrue();
	}

	@Test
	void findsNodeByDotSeparatedPath() throws Exception {
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "data.code").asInt()).isEqualTo(401);
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "data.missing")).isNull();
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "missing.code")).isNull();
	}

	@Test
	void pathLookupDoesNotParseArrayIndexesOrTrimSpaces() throws Exception {
		// 不解析数组下标，也不裁剪路径中的空白
		assertThat(JsonUtils.findPath("{\"data\":[{\"code\":401}]}", "data[0].code")).isNull();
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "data.code ")).isNull();
	}

	@Test
	void pathLookupIgnoresTrailingEmptySegmentOnly() throws Exception {
		// 末尾空段按 String.split 语义忽略，中间空段不忽略
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "data.code.").asInt()).isEqualTo(401);
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", "data..code")).isNull();
	}

	@Test
	void pathLookupOnMissingRootOrNonObjectReturnsNull() throws Exception {
		assertThat(JsonUtils.find(null, "data.code")).isNull();
		assertThat(JsonUtils.findPath("{\"data\":401}", "data.code")).isNull();
		assertThat(JsonUtils.findPath("", "data.code")).isNull();
	}

	@Test
	void nullPathIsTreatedAsNotFoundInsteadOfThrowing() throws Exception {
		// 路径为 null 时按「找不到」处理，不抛 NPE：调用方可能拿到未初始化的配置项
		assertThat(JsonUtils.find(JsonUtils.readTree("{\"data\":{\"code\":401}}"), null)).isNull();
		assertThat(JsonUtils.findPath("{\"data\":{\"code\":401}}", null)).isNull();
	}

	private static OAuth2AccessToken token() {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken("t");
		token.setTtl(60L);
		token.setExpireAt(123L);
		return token;
	}

	/** 仅用于证明「实例化哪个类由 JSON 里的字符串决定」 */
	@Getter
	@Setter
	public static class ProbeBean {

		static final AtomicBoolean INSTANTIATED = new AtomicBoolean();

		private boolean flagged;

		public ProbeBean() {
			INSTANTIATED.set(true);
		}

	}

}
