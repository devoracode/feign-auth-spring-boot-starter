package io.github.devoracode.feignauth.feign;

import feign.Request;
import feign.RetryableException;
import feign.Retryer;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.support.PathUtils;
import org.springframework.util.Assert;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按最终目标服务选择 Feign {@link Retryer.Default} 或 {@link Retryer#NEVER_RETRY}，
 * 并只允许服务配置声明的失败类型、HTTP 方法和路径重放。
 */
final class SafeMethodRetryer implements Retryer {

	private final ServiceMatcher serviceMatcher;

	private final FeignAuthProperties.Retry defaultRetry;

	private Retryer delegate;

	SafeMethodRetryer() {
		this(new ServiceMatcher(new FeignAuthProperties()));
	}

	SafeMethodRetryer(ServiceMatcher serviceMatcher) {
		this(serviceMatcher, new FeignAuthProperties.Retry());
	}

	private SafeMethodRetryer(ServiceMatcher serviceMatcher, FeignAuthProperties.Retry defaultRetry) {
		Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
		Assert.notNull(defaultRetry, "defaultRetry must not be null");
		this.serviceMatcher = serviceMatcher;
		this.defaultRetry = defaultRetry;
	}

	/**
	 * 解析请求对应的服务级策略；未匹配服务时使用内置默认策略。
	 * <p>例：{@code retryer.continueOrPropagate(failure)}。
	 * @param exception 上一次调用抛出的可重试异常
	 * @throws RetryableException 策略不允许该次重放，或重试次数已用尽时传播原异常
	 */
	@Override
	public void continueOrPropagate(RetryableException exception) {
		Request request = exception.request();
		if (request == null) {
			throw exception;
		}

		UrlParts resolvedRequest = resolveRequest(request);
		if (resolvedRequest == null) {
			throw exception;
		}
		ResolvedService resolvedService = resolveService(resolvedRequest);
		FeignAuthProperties.Retry retry = (resolvedService != null && resolvedService.getService() != null
				&& resolvedService.getService().getRetry() != null)
				? resolvedService.getService().getRetry() : this.defaultRetry;
		String retryPath = resolvedService != null
				? resolvedService.routePathOr(resolvedRequest.getRequestPath()) : resolvedRequest.getRequestPath();
		RetryPolicy policy = RetryPolicy.from(retry, retryPath);
		if (!policy.canRetry(exception, request)) {
			throw exception;
		}
		if (policy.strategy == FeignAuthProperties.Retry.Strategy.NEVER_RETRY) {
			Retryer.NEVER_RETRY.continueOrPropagate(exception);
			return;
		}
		if (this.delegate == null) {
			this.delegate = new Retryer.Default(policy.initialBackoffMillis, policy.maxBackoffMillis,
					policy.maxAttempts);
		}
		this.delegate.continueOrPropagate(exception);
	}

	private ResolvedService resolveService(UrlParts resolvedRequest) {
		try {
			return this.serviceMatcher.match(resolvedRequest.getBaseUrl(), resolvedRequest.getRequestPath());
		}
		catch (RuntimeException ex) {
			// 重试路由失败不能覆盖真正需要传播的 RetryableException。
			return null;
		}
	}

	private static UrlParts resolveRequest(Request request) {
		try {
			return UrlParts.parse(request.url());
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	/**
	 * 为新的 Feign 调用创建独立的策略与尝试状态。
	 * <p>例：{@code Retryer requestRetryer = retryer.clone()}。
	 * @return 新的重试器
	 */
	@Override
	public Retryer clone() {
		return new SafeMethodRetryer(this.serviceMatcher, this.defaultRetry);
	}

	private static final class RetryPolicy {

		private final FeignAuthProperties.Retry.Strategy strategy;

		private final int maxAttempts;

		private final long initialBackoffMillis;

		private final long maxBackoffMillis;

		private final boolean retryTokenExpired;

		private final boolean retryTransportError;

		private final Set<Request.HttpMethod> alwaysRetryMethods;

		private final Map<Request.HttpMethod, List<String>> pathPrefixes;

		private final String requestPath;

		private RetryPolicy(FeignAuthProperties.Retry retry, String requestPath) {
			this.strategy = retry.getStrategy();
			this.maxAttempts = retry.getMaxAttempts();
			this.initialBackoffMillis = retry.getInitialBackoff().toMillis();
			this.maxBackoffMillis = retry.getMaxBackoff().toMillis();
			this.retryTokenExpired = retry.getRetryOn().isTokenExpired();
			this.retryTransportError = retry.getRetryOn().isTransportError();
			this.alwaysRetryMethods = methods(retry.getAlwaysRetryMethods());
			this.pathPrefixes = pathPrefixes(retry.getPathPrefixes());
			this.requestPath = PathUtils.normalizeRequestPath(requestPath);
		}

		private static RetryPolicy from(FeignAuthProperties.Retry retry, String requestPath) {
			return new RetryPolicy(retry, requestPath);
		}

		private boolean canRetry(RetryableException exception, Request request) {
			if (this.strategy == FeignAuthProperties.Retry.Strategy.NEVER_RETRY) {
				return true;
			}
			boolean tokenExpired = exception instanceof FeignAuthRetryableException;
			if (tokenExpired ? !this.retryTokenExpired : !this.retryTransportError) {
				return false;
			}
			Request.HttpMethod method = request.httpMethod();
			return method != null && (this.alwaysRetryMethods.contains(method)
					|| matchesConfiguredPath(method));
		}

		private boolean matchesConfiguredPath(Request.HttpMethod method) {
			List<String> prefixes = this.pathPrefixes.get(method);
			if (prefixes == null || prefixes.isEmpty()) {
				return false;
			}
			for (String prefix : prefixes) {
				if ("/".equals(prefix) || this.requestPath.equals(prefix)
						|| (!this.requestPath.isEmpty() && this.requestPath.startsWith(prefix + "/"))) {
					return true;
				}
			}
			return false;
		}

		private static Set<Request.HttpMethod> methods(List<String> configuredMethods) {
			if (configuredMethods == null || configuredMethods.isEmpty()) {
				return Collections.emptySet();
			}
			Set<Request.HttpMethod> methods = new LinkedHashSet<>();
			for (String method : configuredMethods) {
				Request.HttpMethod parsed = method(method);
				if (parsed != null) {
					methods.add(parsed);
				}
			}
			return Collections.unmodifiableSet(methods);
		}

		private static Map<Request.HttpMethod, List<String>> pathPrefixes(Map<String, List<String>> configuredPaths) {
			if (configuredPaths == null || configuredPaths.isEmpty()) {
				return Collections.emptyMap();
			}
			Map<Request.HttpMethod, List<String>> paths = new LinkedHashMap<>();
			for (Map.Entry<String, List<String>> entry : configuredPaths.entrySet()) {
				Request.HttpMethod method = method(entry.getKey());
				if (method != null) {
					paths.put(method, normalizePrefixes(entry.getValue()));
				}
			}
			return Collections.unmodifiableMap(paths);
		}

		private static Request.HttpMethod method(String value) {
			if (value == null || value.trim().isEmpty()) {
				return null;
			}
			try {
				return Request.HttpMethod.valueOf(value.trim().toUpperCase(Locale.ROOT));
			}
			catch (IllegalArgumentException ex) {
				return null;
			}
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

	}

}
