package io.github.devoracode.feignauth.support;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;

import java.time.Duration;

/** 取号 HTTP 客户端超时的校验与毫秒转换。 */
public final class HttpTimeouts {

	private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);

	private static final Duration MAX_TIMEOUT = Duration.ofMillis(Integer.MAX_VALUE);

	private HttpTimeouts() {
	}

	/**
	 * 要求超时至少为 1 毫秒，因为更短的正时长转为整数毫秒会得到 0，表示无限等待。
	 *
	 * <p>例：{@code HttpTimeouts.requirePositive("feign-auth.http.socket-timeout", Duration.ofSeconds(5))}。
	 *
	 * @param key 配置键，用于定位无效配置
	 * @param timeout 配置的超时时长
	 * @throws FeignAuthConfigurationException 超时为空或小于 1 毫秒
	 */
	public static void requirePositive(String key, Duration timeout) {
		if (timeout == null || timeout.compareTo(MIN_TIMEOUT) < 0) {
			throw new FeignAuthConfigurationException("FeignAuth: invalid configuration " + key + "=" + timeout
					+ ", must be a positive duration (0 means infinite wait)");
		}
	}

	/**
	 * 校验超时并转为 HttpClient 所需的整数毫秒，转换前比较上限以避免溢出。
	 *
	 * <p>例：{@code HttpTimeouts.toMillis("feign-auth.http.socket-timeout", Duration.ofSeconds(5))} 返回 {@code 5000}。
	 *
	 * @param key 配置键，用于定位无效配置
	 * @param timeout 配置的超时时长
	 * @return 向下取整后的毫秒数，最大为 {@link Integer#MAX_VALUE}
	 * @throws FeignAuthConfigurationException 超时为空或小于 1 毫秒
	 */
	public static int toMillis(String key, Duration timeout) {
		requirePositive(key, timeout);
		return timeout.compareTo(MAX_TIMEOUT) > 0 ? Integer.MAX_VALUE : (int) timeout.toMillis();
	}

}
