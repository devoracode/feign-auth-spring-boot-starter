package io.github.devoracode.feignauth.header;

import feign.RequestTemplate;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * Feign 业务请求传给 {@link HeaderCustomizer} 的上下文；字段引用固定，引用的模板本身仍可变。
 *
 * @author Wenjie Liu
 * @since 1.14.0
 * @see TokenRequestContext
 */
@Getter
@EqualsAndHashCode
@RequiredArgsConstructor
public final class RequestContext {

	/** 逻辑服务名。例：{@code context.getServiceName()}。 */
	private final String serviceName;

	/** 匹配的服务配置。例：{@code context.getService().getBaseUrl()}。 */
	private final FeignAuthProperties.Service service;

	/** 业务请求路径。例：{@code context.getRequestPath()}。 */
	private final String requestPath;

	/** 原始可变模板；可读取但不应修改请求目标。例：{@code context.getTemplate().queries()}。 */
	private final RequestTemplate template;

	/**
	 * 读取模板当前的查询参数。
	 * <p>例：{@code Map<String, ?> params = context.getQueryParams()}。
	 * @return 查询参数映射；没有查询参数时返回空映射
	 */
	public Map<String, ?> getQueryParams() {
		return this.template.queries();
	}

	/**
	 * 读取模板当前的 HTTP 方法。
	 * <p>例：{@code "POST".equals(context.getMethod())}。
	 * @return HTTP 方法名
	 */
	public String getMethod() {
		return this.template.method();
	}

	/**
	 * 读取模板提供的请求体字节；不额外复制。
	 * <p>例：{@code byte[] body = context.getBody()}。
	 * @return 请求体字节；无请求体时可能为 {@code null}
	 */
	public byte[] getBody() {
		return this.template.body();
	}

}
