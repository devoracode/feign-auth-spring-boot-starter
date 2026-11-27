package io.github.devoracode.feignauth.feign;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 为发出的 Feign 请求解析得到的服务配置。
 *
 * @author Wenjie Liu
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public final class ResolvedService {

	private final String serviceName;

	private final FeignAuthProperties.Service service;

	/** 相对于所选服务基础路径的归一化请求路径；未提供时为 {@code null}。 */
	private final String relativeRequestPath;

	/**
	 * 构造不携带服务内路径的匹配结果，调用方仍使用完整请求路径。
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 */
	public ResolvedService(String serviceName, FeignAuthProperties.Service service) {
		this(serviceName, service, null);
	}

	String routePathOr(String requestPath) {
		return this.relativeRequestPath != null ? this.relativeRequestPath : requestPath;
	}

}
