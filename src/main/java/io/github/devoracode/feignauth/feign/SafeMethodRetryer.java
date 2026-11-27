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

	@Override
	public Retryer clone() {
		return new SafeMethodRetryer();
	}

}
