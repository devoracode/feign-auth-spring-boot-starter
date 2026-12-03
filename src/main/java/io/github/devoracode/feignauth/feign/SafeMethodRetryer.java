package io.github.devoracode.feignauth.feign;

import feign.Request;
import feign.RetryableException;
import feign.Retryer;

import java.util.concurrent.TimeUnit;

/**
 * 仅重放实际请求方法为 GET、HEAD 或 OPTIONS 的请求。
 */
final class SafeMethodRetryer implements Retryer {

	private final Retryer delegate = new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2);

	/**
	 * 只对 GET、HEAD 和 OPTIONS 应用重试次数与退避策略；其他方法直接传播异常。
	 * <p>例：{@code retryer.continueOrPropagate(failure)}。
	 * @param exception 上一次调用抛出的可重试异常
	 * @throws RetryableException 非读方法，或重试次数已用尽时传播原异常
	 */
	@Override
	public void continueOrPropagate(RetryableException exception) {
		Request request = exception.request();
		Request.HttpMethod method = request != null ? request.httpMethod() : null;
		if (method != Request.HttpMethod.GET && method != Request.HttpMethod.HEAD
				&& method != Request.HttpMethod.OPTIONS) {
			throw exception;
		}
		this.delegate.continueOrPropagate(exception);
	}

	/**
	 * 为新的 Feign 调用创建独立的重试状态，不继承已有的尝试次数。
	 * <p>例：{@code Retryer requestRetryer = retryer.clone()}。
	 * @return 新的重试器
	 */
	@Override
	public Retryer clone() {
		return new SafeMethodRetryer();
	}

}
