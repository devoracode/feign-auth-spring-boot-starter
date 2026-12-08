package io.github.devoracode.feignauth.feign;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 为发出的 Feign 请求解析得到的服务配置。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public final class ResolvedService {

	/** 已匹配的逻辑服务名。例：{@code resolved.getServiceName()}。 */
	private final String serviceName;

	/** 已匹配的服务配置。例：{@code resolved.getService().getAuth()}。 */
	private final FeignAuthProperties.Service service;

	/** 相对于服务基础路径的请求路径，可为 {@code null}。例：{@code resolved.getRelativeRequestPath()}。 */
	private final String relativeRequestPath;

	/**
	 * 构造不携带服务内路径的匹配结果，调用方仍使用完整请求路径。
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 */
	public ResolvedService(String serviceName, FeignAuthProperties.Service service) {
		this(serviceName, service, null);
	}

	/** 优先使用服务内路径；未解析服务内路径时沿用完整请求路径。 */
	String routePathOr(String requestPath) {
		return this.relativeRequestPath != null ? this.relativeRequestPath : requestPath;
	}

}
