package io.github.devoracode.feignauth.support;

import com.fasterxml.jackson.databind.JsonNode;

/** 按点分隔的字段路径查找 JSON 节点。 */
public final class JsonNodePaths {

	private JsonNodePaths() {
	}

	/**
	 * 逐段读取 JSON 对象的字段，不解析数组下标，也不裁剪路径中的空白。
	 * 与 {@link String#split(String)} 一致，末尾空段会被忽略。
	 *
	 * <p><b>示例：</b></p>
	 * <pre>{@code
	 * JsonNode root = new ObjectMapper().readTree("{\"data\":{\"code\":401}}");
	 * JsonNode code = JsonNodePaths.find(root, "data.code");
	 * }</pre>
	 *
	 * @param root 起始节点
	 * @param path 非 {@code null} 的点分字段路径
	 * @return 找到的节点（包括 JSON null 节点）；字段缺失或无法继续按字段查找时返回 {@code null}
	 */
	public static JsonNode find(JsonNode root, String path) {
		JsonNode node = root;
		for (String field : path.split("\\.")) {
			if (node == null || !node.isObject()) {
				return null;
			}
			node = node.get(field);
		}
		return node;
	}

}
