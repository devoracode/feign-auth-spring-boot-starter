package io.github.devoracode.feignauth.support;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * 基于 Jackson 的固定类型 JSON 读写工具。
 *
 * <p>不开启 default typing：写出的 JSON 不带 {@code @class} 等类型元数据，读取时也不以
 * JSON 里的类名决定实例化哪个类——数据可被第三方写入时（共享 Redis、与其他业务共库等），
 * 那等于把反序列化攻击面交给外部输入。读取仅忽略旧条目中的 {@code @class}，未知字段仍会
 * 报错，因此其他业务的 JSON 对象不会被读成字段全空的目标对象。
 */
public final class JsonUtils {

	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
			.addMixIn(Object.class, IgnoreTypeMetadataMixin.class);

	private JsonUtils() {
	}

	/**
	 * 将对象写成不带类型元数据的 JSON 文本。
	 * <p>例：{@code String json = JsonUtils.toJson(token);}。
	 * @param value 待写出的对象
	 * @return JSON 文本；{@code null} 入参返回 {@code null}
	 * @throws IllegalArgumentException 对象无法写成 JSON
	 */
	public static String toJson(Object value) {
		if (value == null) {
			return null;
		}
		try {
			return OBJECT_MAPPER.writeValueAsString(value);
		}
		catch (JsonProcessingException ex) {
			throw new IllegalArgumentException("Cannot serialize object to JSON: " + ex.getMessage(), ex);
		}
	}

	/**
	 * 将 JSON 文本读取为指定类型，忽略旧条目中的类名元数据。
	 * <p>例：{@code OAuth2AccessToken token = JsonUtils.fromJson(json, OAuth2AccessToken.class);}。
	 * @param json JSON 文本
	 * @param type 目标类型
	 * @param <T> 目标类型
	 * @return 反序列化的对象；{@code null} 或空输入返回 {@code null}
	 * @throws IllegalArgumentException 非法 JSON 或含目标类型之外的未知字段
	 */
	public static <T> T fromJson(String json, Class<T> type) {
		if (json == null || json.isEmpty()) {
			return null;
		}
		try {
			return OBJECT_MAPPER.readValue(json, type);
		}
		catch (IOException ex) {
			throw new IllegalArgumentException(
					"Could not deserialize JSON to " + type.getName() + ": " + ex.getMessage(), ex);
		}
	}

	@JsonIgnoreProperties(value = { "@class" }, allowGetters = true)
	private interface IgnoreTypeMetadataMixin {
	}

}