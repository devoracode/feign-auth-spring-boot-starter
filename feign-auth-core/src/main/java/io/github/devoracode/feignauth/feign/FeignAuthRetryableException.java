package io.github.devoracode.feignauth.feign;

import feign.Request;
import feign.RetryableException;

import java.util.Date;

/**
 * 标记由 feign-auth 令牌驱逐产生的可重试异常，避免依赖不同 Feign 版本中已变化的
 * {@code RetryableException#retryAfter()} 方法。
 */
final class FeignAuthRetryableException extends RetryableException {

	private static final long serialVersionUID = 1L;

	FeignAuthRetryableException(int status, String message, Request.HttpMethod method, Date retryAfter,
	                            Request request) {
		super(status, message, method, retryAfter, request);
	}

}
