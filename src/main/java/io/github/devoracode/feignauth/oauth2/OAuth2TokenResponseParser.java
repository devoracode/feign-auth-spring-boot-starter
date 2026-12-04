package io.github.devoracode.feignauth.oauth2;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.support.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 将 OAuth2 令牌端点的响应解析为 {@link OAuth2AccessToken} 实例。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Slf4j
public class OAuth2TokenResponseParser {

	private static final long DEFAULT_EXPIRES_IN_SECONDS = 7200L;

	// TTL 上限取 1 天：超长有效期收敛为每日刷新，同时保证 *1000 不会 long 溢出
	private static final long MAX_TTL_SECONDS = 24 * 60 * 60L;

	// 生效 TTL 的下限：令牌存活期的 1/10。提前刷新窗口一旦吃满整个有效期，
	// TTL 会被压到 1 秒——缓存几乎每存活一秒就要重新取号，令牌端点被打爆
	private static final int MIN_REFRESH_DIVISOR = 10;

	private static final int MAX_EXPIRES_IN_SEARCH_DEPTH = 3;

	private static final List<String> TOKEN_ERROR_CODES = Arrays.asList("invalid_request", "invalid_client",
			"invalid_grant", "unauthorized_client", "unsupported_grant_type", "invalid_scope");

	private static final List<String> EXPIRES_IN_FIELD_NAMES = Arrays.asList("expires_in", "expiresIn", "expire_in",
			"expireIn");

	// 已提醒过的 expire-ahead-seconds 取值：同一份配置反复取号时只提醒一次，
	// 避免把令牌端点的每一次取号都变成一条 WARN
	private final Set<String> warnedExpireAheadSeconds = ConcurrentHashMap.newKeySet();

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
			// 带上令牌端点返回的状态码：使用方可据此区分 401（凭证不对）与 5xx（对端故障）
			throw new FeignAuthTokenException(statusCode, describeFailure(statusCode, body));
		}
		try {
			if (StringUtils.isBlank(body)) {
				throw new FeignAuthTokenException("Token response body is empty");
			}
			JsonNode root = JsonUtils.readTree(body);
			String token = extractAccessToken(root, tokenField);
			long expiresIn = resolveExpiresInSeconds(root, configuredExpiresInSeconds);
			long refreshIn = resolveRefreshInSeconds(expireAheadSeconds, expiresIn);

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

	/**
	 * 计算生效的缓存 TTL，并对「提前刷新窗口大于令牌有效期」的配置打一条去重 WARN。
	 *
	 * <p>三段钳制依次是：
	 * <ol>
	 * <li>{@code expireAhead = clamp(expireAheadSeconds, 0, expiresIn - 1)}：0 秒 TTL 会破坏
	 * Redis {@code SETEX}，并让本地缓存立即过期；</li>
	 * <li>{@code refreshIn = max(1, expiresIn - expireAhead)}：TTL 至少 1 秒；</li>
	 * <li>{@code refreshIn = max(refreshIn, expiresIn / 10)}：提前刷新窗口不得吃掉超过 9/10 的
	 * 有效期。否则 TTL 会塌缩到几乎为零——缓存每存活一秒就要重新取号，令牌端点被打爆。</li>
	 * </ol>
	 *
	 * @param expireAheadSeconds 配置的提前刷新窗口（秒）
	 * @param expiresIn 令牌的实际有效期（秒）
	 * @return 生效的缓存 TTL（秒）
	 */
	private long resolveRefreshInSeconds(long expireAheadSeconds, long expiresIn) {
		long expireAhead = Math.max(0L, Math.min(expireAheadSeconds, expiresIn - 1L));
		long refreshIn = Math.max(1L, expiresIn - expireAhead);
		long minRefreshIn = Math.max(1L, expiresIn / MIN_REFRESH_DIVISOR);
		if (refreshIn < minRefreshIn) {
			refreshIn = minRefreshIn;
		}
		if (expireAheadSeconds > expiresIn - minRefreshIn) {
			warnExpireAheadTooLarge(expireAheadSeconds, expiresIn, refreshIn, minRefreshIn);
		}
		return refreshIn;
	}

	/**
	 * 提醒「提前刷新窗口」配得过大；同一个取值只提醒一次。
	 *
	 * <p>去重按 {@code expire-ahead-seconds} 的取值而非「实际有效期」：IdP 返回的
	 * {@code expires_in} 可能是随时间递减的剩余寿命，用它做键会让告警随每次取号重复出现。
	 * 告警说的是配置问题，配置不变就不该反复提。
	 *
	 * @param expireAheadSeconds 配置的提前刷新窗口（秒）
	 * @param expiresIn 令牌的实际有效期（秒）
	 * @param refreshIn 生效的缓存 TTL（秒）
	 * @param minRefreshIn 生效 TTL 的下限（秒）
	 */
	private void warnExpireAheadTooLarge(long expireAheadSeconds, long expiresIn, long refreshIn,
			long minRefreshIn) {
		if (!log.isWarnEnabled() || !this.warnedExpireAheadSeconds.add(Long.toString(expireAheadSeconds))) {
			return;
		}
		log.warn("FeignAuth [oauth2] expire-ahead-seconds exceeds the token lifetime: "
				+ "config='feign-auth.services.<name>.auth.expire-ahead-seconds', value={}s, expiresIn={}s, "
				+ "effective cache TTL={}s (floor {}s); reduce expire-ahead-seconds to keep the cached token alive "
				+ "longer", expireAheadSeconds, expiresIn, refreshIn, minRefreshIn);
	}

	/** 提取允许公开的 OAuth2 错误码；不拼接任意响应正文或错误描述。 */
	private String describeFailure(int statusCode, String body) {
		String message = "Token request failed: " + statusCode;
		if (StringUtils.isBlank(body)) {
			return message;
		}
		try {
			JsonNode root = JsonUtils.readTree(body);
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
			String token = accessTokenValue(JsonUtils.find(root, tokenField.trim()));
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
