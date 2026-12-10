package io.github.devoracode.feignauth.feign;

import feign.Request;
import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.support.PathUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 重放 GET、HEAD、OPTIONS，以及命中白名单路径的 POST 查询请求。
 */
final class SafeMethodRetryer implements Retryer {

	private final List<String> postQueryPathPrefixes;

	private final Retryer delegate;

	SafeMethodRetryer() {
		this(Collections.emptyList());
	}

	SafeMethodRetryer(List<String> postQueryPathPrefixes) {
		this.postQueryPathPrefixes = normalizePrefixes(postQueryPathPrefixes);
		this.delegate = new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2);
	}

	/**
	 * 对 GET、HEAD、OPTIONS 和命中白名单的 POST 应用重试次数与退避策略；其他请求直接传播异常。
	 * <p>例：{@code retryer.continueOrPropagate(failure)}。
	 * @param exception 上一次调用抛出的可重试异常
	 * @throws RetryableException 请求不在安全重放范围内，或重试次数已用尽时传播原异常
	 */
	@Override
	public void continueOrPropagate(RetryableException exception) {
		Request request = exception.request();
		if (!isRetryable(request)) {
			throw exception;
		}
		this.delegate.continueOrPropagate(exception);
	}

	private boolean isRetryable(Request request) {
		if (request == null) {
			return false;
		}
		Request.HttpMethod method = request.httpMethod();
		if (method == Request.HttpMethod.GET || method == Request.HttpMethod.HEAD
				|| method == Request.HttpMethod.OPTIONS) {
			return true;
		}
		return method == Request.HttpMethod.POST && matchesPostQueryPath(request.url());
	}

	private boolean matchesPostQueryPath(String url) {
		if (url == null) {
			return false;
		}
		URI uri;
		try {
			uri = URI.create(url);
		}
		catch (IllegalArgumentException ex) {
			return false;
		}
		String path = PathUtils.normalizeRequestPath(uri.getRawPath());
		for (String prefix : this.postQueryPathPrefixes) {
			if ("/".equals(prefix)
					|| (!path.isEmpty() && (path.equals(prefix) || path.startsWith(prefix + "/")))) {
				return true;
			}
		}
		return false;
	}

	private static List<String> normalizePrefixes(List<String> prefixes) {
		if (prefixes == null || prefixes.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> normalized = new ArrayList<>(prefixes.size());
		for (String prefix : prefixes) {
			String value = PathUtils.normalizeRequestPath(prefix);
			if (!value.isEmpty()) {
				normalized.add(value);
			}
		}
		return Collections.unmodifiableList(normalized);
	}

	/**
	 * 为新的 Feign 调用创建独立的重试状态，不继承已有的尝试次数。
	 * <p>例：{@code Retryer requestRetryer = retryer.clone()}。
	 * @return 新的重试器
	 */
	@Override
	public Retryer clone() {
		return new SafeMethodRetryer(this.postQueryPathPrefixes);
	}

}
