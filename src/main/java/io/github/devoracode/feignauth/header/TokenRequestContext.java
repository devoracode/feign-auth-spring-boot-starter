package io.github.devoracode.feignauth.header;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.Collections;
import java.util.Map;

/**
 * OAuth2 取号请求传给 {@link HeaderCustomizer} 的上下文；字段引用固定，参数暴露为只读视图。
 *
 * @author devoracode
 * @since 1.14.0
 * @see RequestContext
 */
@Getter
@EqualsAndHashCode
public final class TokenRequestContext {

	/** 逻辑服务名。例：{@code context.getServiceName()}。 */
	private final String serviceName;

	/** 取号对应的服务配置。例：{@code context.getService().getBaseUrl()}。 */
	private final FeignAuthProperties.Service service;

	/** 已选中的客户端配置。例：{@code context.getClient().getId()}。 */
	private final FeignAuthProperties.Client client;

	/** 只读参数视图，可能含凭据，不应整体记录。例：{@code context.getParameters().get("grant_type")}。 */
	private final Map<String, String> parameters;

	public TokenRequestContext(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Client client, Map<String, String> parameters) {
		this.serviceName = serviceName;
		this.service = service;
		this.client = client;
		this.parameters = parameters != null ? Collections.unmodifiableMap(parameters) : Collections.emptyMap();
	}

}
