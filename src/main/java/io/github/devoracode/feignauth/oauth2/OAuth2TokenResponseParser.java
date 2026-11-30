package io.github.devoracode.feignauth.oauth2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.Assert;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将 OAuth2 令牌端点的响应解析为 {@link OAuth2AccessToken} 实例。
 *
 * @author Wenjie Liu
 * @since 1.0.0
 */
public class OAuth2TokenResponseParser {

	private static final long DEFAULT_EXPIRES_IN_SECONDS = 7200L;

	// TTL 上限取 1 天：超长有效期收敛为每日刷新，同时保证 *1000 不会 long 溢出
	private static final long MAX_TTL_SECONDS = 24 * 60 * 60L;

	private static final int MAX_EXPIRES_IN_SEARCH_DEPTH = 3;

	private static final List<String> TOKEN_ERROR_CODES = Arrays.asList("invalid_request", "invalid_client",
			"invalid_grant", "unauthorized_client", "unsupported_grant_type", "invalid_scope");

	private static final List<String> EXPIRES_IN_FIELD_NAMES = Arrays.asList("expires_in", "expiresIn", "expire_in",
			"expireIn");

	private final ObjectMapper objectMapper;

	public OAuth2TokenResponseParser(ObjectMapper objectMapper) {
		Assert.notNull(objectMapper, "objectMapper must not be null");
		this.objectMapper = objectMapper;
	}

	/**
	 * 解析令牌端点返回的 HTTP 响应。
	 * <pre>{@code
	 * OAuth2AccessToken token = parser.parse(
	 *         200, "{\"access_token\":\"example-token\",\"expires_in\":600}", 60, null, null);
	 * }</pre>
	 * @param statusCode 令牌响应的 HTTP 状态码
	 * @param body 原始响应体
	 * @param expireAheadSeconds 令牌到期前多少秒即应刷新
	 * @param tokenField 访问令牌可选的点分隔 JSON 路径
	 * @param configuredExpiresInSeconds 可选的配置令牌 TTL（秒）；为正数时覆盖
	 *        对响应体的解析
	 * @return 装配完成的访问令牌
	 * @throws FeignAuthTokenException 响应不是成功状态、JSON 不可解析或令牌字段无效
	 */
	public OAuth2AccessToken parse(int statusCode, String body, long expireAheadSeconds, String tokenField,
			Long configuredExpiresInSeconds) {
		if (statusCode < 200 || statusCode >= 300) {
			throw new FeignAuthTokenException(describeFailure(statusCode, body));
		}
		try {
			JsonNode root = this.objectMapper.readTree(body == null ? "" : body);
			String token = extractAccessToken(root, tokenField);
			long expiresIn = resolveExpiresInSeconds(root, configuredExpiresInSeconds);
			// 钳制取值使 refreshIn 始终 >= 1：0 秒 TTL 会破坏 Redis SETEX，
			// 并导致本地缓存立即过期（引发令牌端点请求风暴）。
			long expireAhead = Math.max(0L, Math.min(expireAheadSeconds, expiresIn - 1L));
			long refreshIn = Math.max(1L, expiresIn - expireAhead);

			OAuth2AccessToken accessToken = new OAuth2AccessToken();
			accessToken.setAccessToken(token);
			// 巨大 expires_in（如服务端误把毫秒当秒返回）不得溢出为负 expireAt，
			// 否则 token 立即被判过期、每个请求都触发取号；统一钳制到 1 天上限。
			long safeRefreshIn = Math.min(refreshIn, MAX_TTL_SECONDS);
			accessToken.setExpireAt(System.currentTimeMillis() + safeRefreshIn * 1000L);
			accessToken.setTtl(safeRefreshIn);
			return accessToken;
		}
		catch (FeignAuthTokenException ex) {
			throw ex;
		}
		catch (Exception ex) {
			throw new FeignAuthTokenException("Parse token response failed: " + ex.getClass().getSimpleName());
		}
	}

	/** 提取允许公开的 OAuth2 错误码；不拼接任意响应正文或错误描述。 */
	private String describeFailure(int statusCode, String body) {
		String message = "Token request failed: " + statusCode;
		if (StringUtils.isBlank(body)) {
			return message;
		}
		try {
			JsonNode root = this.objectMapper.readTree(body);
			String error = textValue(root.get("error"));
			return TOKEN_ERROR_CODES.contains(error) ? message + ", error=" + error : message;
		}
		catch (Exception ignored) {
			return message;
		}
	}

	/** 将非空白的 JSON 标量转为文本，忽略容器节点。 */
	private static String textValue(JsonNode node) {
		if (node == null || !node.isValueNode()) {
			return null;
		}
		String value = node.asText();
		return StringUtils.isNotBlank(value) ? value : null;
	}

	/** 优先使用正数的配置有效期，其次读取响应，找不到时使用内置默认值。 */
	private static long resolveExpiresInSeconds(JsonNode root, Long configuredExpiresInSeconds) {
		if (configuredExpiresInSeconds != null && configuredExpiresInSeconds > 0) {
			return configuredExpiresInSeconds;
		}
		return findExpiresInSeconds(root, DEFAULT_EXPIRES_IN_SECONDS);
	}

	/** 从根节点按层搜索已知的有效期字段，并限制遍历深度。 */
	private static long findExpiresInSeconds(JsonNode root, long defaultValue) {
		List<JsonNode> currentLevel = Collections.singletonList(root);
		for (int depth = 0; depth < MAX_EXPIRES_IN_SEARCH_DEPTH; depth++) {
			for (JsonNode node : currentLevel) {
				if (node != null && node.isObject()) {
					Long value = readPositiveLongFromKnownFields(node);
					if (value != null) {
						return value;
					}
				}
			}
			List<JsonNode> nextLevel = new ArrayList<>();
			for (JsonNode node : currentLevel) {
				collectObjectChildren(node, nextLevel);
			}
			currentLevel = nextLevel;
			if (currentLevel.isEmpty()) {
				break;
			}
		}
		return defaultValue;
	}

	/** 收集下一层对象节点，不进入数组或标量。 */
	private static void collectObjectChildren(JsonNode node, List<JsonNode> children) {
		if (node == null || !node.isObject()) {
			return;
		}
		Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
		while (fields.hasNext()) {
			JsonNode child = fields.next().getValue();
			if (child != null && child.isObject()) {
				children.add(child);
			}
		}
	}

	/** 按预设字段优先级读取第一个有效期值。 */
	private static Long readPositiveLongFromKnownFields(JsonNode node) {
		for (String fieldName : EXPIRES_IN_FIELD_NAMES) {
			Long value = readPositiveLong(node.get(fieldName));
			if (value != null) {
				return value;
			}
		}
		return null;
	}

	/** 将数字或可解析的字符串转换为正整数秒数，否则返回 {@code null}。 */
	private static Long readPositiveLong(JsonNode node) {
		if (node == null || node.isNull()) {
			return null;
		}
		Long value = null;
		if (node.isNumber()) {
			value = node.asLong();
		}
		else if (node.isTextual()) {
			try {
				value = Long.parseLong(StringUtils.strip(node.asText()));
			}
			catch (NumberFormatException ignored) {
				// 忽略，继续
			}
		}
		if (value != null && value > 0) {
			return value;
		}
		return null;
	}

	/** 显式路径配置无效时直接失败；未配置时才按顺序尝试预设字段。 */
	private static String extractAccessToken(JsonNode root, String tokenField) {
		if (StringUtils.isNotBlank(tokenField)) {
			String token = resolveTokenByPath(root, tokenField.trim());
			if (token == null) {
				throw new FeignAuthTokenException(
						"Token field '" + tokenField + "' not found or blank in response");
			}
			return token;
		}
		String token = firstTokenValue(root, "access_token", "accessToken", "token");
		if (token == null) {
			throw new FeignAuthTokenException("Token field not found in response");
		}
		return token;
	}

	/** 按点分隔路径在 JSON 对象中逐层取值，不经过数组。 */
	private static String resolveTokenByPath(JsonNode root, String tokenField) {
		String[] segments = tokenField.split("\\.");
		JsonNode node = root;
		for (String segment : segments) {
			if (node == null || !node.isObject()) {
				return null;
			}
			node = node.get(segment);
		}
		return accessTokenValue(node);
	}

	/** 查找首个可作为令牌的顶层字段。 */
	private static String firstTokenValue(JsonNode root, String... fieldNames) {
		return Arrays.stream(fieldNames)
				.map(root::get)
				.map(OAuth2TokenResponseParser::accessTokenValue)
				.filter(Objects::nonNull)
				.findFirst()
				.orElse(null);
	}

	/** 只接受非空白文本或数字作为令牌，拒绝布尔值、空值和容器。 */
	private static String accessTokenValue(JsonNode node) {
		if (node == null || (!node.isTextual() && !node.isNumber())) {
			return null;
		}
		return textValue(node);
	}

}
