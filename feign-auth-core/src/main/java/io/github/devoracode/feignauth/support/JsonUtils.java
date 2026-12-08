package io.github.devoracode.feignauth.support;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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

	/**
	 * 将 JSON 文本读取为树模型（{@link JsonNode}），供按字段路径查找的场景使用。
	 *
	 * <p>语义与 Jackson 的 {@code ObjectMapper#readTree} 一致：{@code null} 或空输入返回
	 * {@code null}，非法 JSON 抛 {@link JsonProcessingException}。
	 *
	 * <p>例：{@code JsonNode root = JsonUtils.readTree(body);}。
	 * @param json JSON 文本
	 * @return 树模型；{@code null} 或空输入返回 {@code null}
	 * @throws JsonProcessingException JSON 非法
	 */
	public static JsonNode readTree(String json) throws JsonProcessingException {
		if (json == null || json.isEmpty()) {
			return null;
		}
		return OBJECT_MAPPER.readTree(json);
	}

	/**
	 * 按点分隔的字段路径在树模型中查找节点。
	 *
	 * <p>逐段读取 JSON 对象的字段：不解析数组下标、也不裁剪路径中的空白；末尾空段被忽略
	 * （与 {@link String#split(String)} 一致），中间空段不忽略。
	 *
	 * <p>例：{@code JsonNode code = JsonUtils.find(root, "data.code");}。
	 * @param root 起始节点
	 * @param path 点分字段路径；{@code null} 时不做查找
	 * @return 找到的节点（包括 JSON null 节点）；路径为 {@code null}、字段缺失或无法继续按字段查找时
	 *         返回 {@code null}
	 */
	public static JsonNode find(JsonNode root, String path) {
		if (path == null) {
			return null;
		}
		JsonNode node = root;
		for (String field : path.split("\\.")) {
			if (node == null || !node.isObject()) {
				return null;
			}
			node = node.get(field);
		}
		return node;
	}

	/**
	 * 读取 JSON 文本并按点分隔的字段路径查找节点。
	 *
	 * <p>例：{@code JsonNode code = JsonUtils.findPath(body, "data.code");}。
	 * @param json JSON 文本
	 * @param path 点分字段路径；{@code null} 时不做查找
	 * @return 找到的节点；文本为空、路径为 {@code null}、字段缺失或无法继续按字段查找时返回 {@code null}
	 * @throws JsonProcessingException JSON 非法
	 */
	public static JsonNode findPath(String json, String path) throws JsonProcessingException {
		return find(readTree(json), path);
	}

	@JsonIgnoreProperties(value = { "@class" }, allowGetters = true)
	private interface IgnoreTypeMetadataMixin {
	}

}
