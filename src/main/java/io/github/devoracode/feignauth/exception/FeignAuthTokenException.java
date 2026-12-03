package io.github.devoracode.feignauth.exception;

import feign.FeignException;
import feign.Request;

/**
 * 运行时无法获取或解析 OAuth2 访问令牌时抛出；远端返回 4xx/5xx 时也用它承载远端错误。
 *
 * <p>典型原因包括：令牌端点返回非 2xx 响应、响应体无法解析为 JSON、
 * 响应中的 token 字段缺失或为空、以及调用令牌端点时的网络层故障。
 *
 * <p>与 {@link FeignAuthConfigurationException} 不同，此异常可能只是
 * 暂时性的，调用方可以选择捕获它并进行降级处理。
 *
 * <p><strong>继承 {@link FeignException} 是有意的</strong>：远端错误原本由 Feign 的
 * {@code ErrorDecoder} 抛出 {@code FeignException}（及其 {@code BadRequest} / {@code NotFound}
 * 等子类），使用方的 {@code catch (FeignException)}、{@code @ExceptionHandler(FeignException.class)}
 * 与按 {@link FeignException#status()} 分支的逻辑都依赖这一点。继承之后，starter 抛出的远端错误
 * 仍能被这些代码接住，同时保留 {@code FeignAuthTokenException} 这个更精确的类型供单独处理。
 *
 * @author devoracode
 * @since 1.0.0
 */
public class FeignAuthTokenException extends FeignException {

    private static final long serialVersionUID = 1L;

    /**
     * 没有 HTTP 响应时的状态码，与 Feign 自身的约定一致
     * （见 {@code FeignException#errorExecuting}：请求根本没发出去时状态码取 -1）。
     */
    public static final int NO_HTTP_STATUS = -1;

    public FeignAuthTokenException(String message) {
        super(NO_HTTP_STATUS, message);
    }

    public FeignAuthTokenException(String message, Throwable cause) {
        super(NO_HTTP_STATUS, message, cause);
    }

    /**
     * 远端返回了非 2xx 响应时使用：带上状态码，使用方可按状态分支处理。
     * @param status 远端响应的 HTTP 状态码
     * @param message 异常消息
     */
    public FeignAuthTokenException(int status, String message) {
        super(status, message);
    }

    public FeignAuthTokenException(int status, String message, Throwable cause) {
        super(status, message, cause);
    }

    /**
     * 远端错误：带上状态码、请求与响应正文，与 Feign 自身的远端异常携带同样的信息。
     * @param status 远端响应的 HTTP 状态码
     * @param message 异常消息
     * @param request 发出该请求的 Feign 请求；不能为 {@code null}
     * @param cause 原始异常；通常是 Feign 按状态码构造的 {@code FeignException}
     * @param responseBody 响应正文；可为 {@code null}
     */
    public FeignAuthTokenException(int status, String message, Request request, Throwable cause,
            byte[] responseBody) {
        super(status, message, request, cause, responseBody);
    }

}
