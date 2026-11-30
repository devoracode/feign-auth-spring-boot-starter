package io.github.devoracode.feignauth.header;

import feign.RequestTemplate;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.util.Assert;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 业务请求与取号请求的静态、动态请求头组装器。
 *
 * <p>Feign 业务请求路径与 OAuth2 令牌请求路径共用此类，
 * 以确保行为一致并提供单一扩展点。
 *
 * <h3>管线阶段</h3>
 * <ol>
 *   <li><strong>静态阶段</strong> — 首先写入服务配置中声明的 header
 *       （{@code request-headers} 或 {@code token-request-headers}）。
 *       空白名称与 {@code null} 值会被静默跳过。</li>
 *   <li><strong>动态阶段（{@link HeaderCustomizer}）</strong> — 按列表顺序依次调用已注册且
 *       {@link HeaderCustomizer#supports} 返回 {@code true} 的 {@link HeaderCustomizer} Bean。
 *       当 header 名相同时，它们可以覆盖静态配置的值。</li>
 * </ol>
 *
 * <p>业务请求的请求头由本类合并进 {@link RequestTemplate}；令牌请求的请求头交由 HTTP 客户端设置。
 *
 * @author Wenjie Liu
 * @since 1.14.0
 */
@Slf4j
public class HeaderManager {

	private final List<HeaderCustomizer> customizers;

	public HeaderManager() {
		this(Collections.emptyList());
	}

	public HeaderManager(List<HeaderCustomizer> customizers) {
		this.customizers = (customizers != null) ? customizers : Collections.emptyList();
	}

	// ── 业务请求 ───────────────────────────────────────────────────────

	/**
	 * 构建 Feign 业务请求的附加 header，并将其写入提供的 {@link RequestTemplate}。
	 *
	 * <p>阶段 1 读取 {@code FeignAuthProperties.Auth.getRequestHeaders()} 中的映射。
	 * 阶段 2 对每个匹配的定制器调用
	 * {@link HeaderCustomizer#customize(RequestContext, HttpHeaders)}。
	 * <p>例：{@code manager.applyRequestHeaders("orders", service, "/v1/orders", template)}。
	 *
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 * @param requestPath 归一化后的请求路径
	 * @param template 用于写入 header 的 Feign 请求模板
	 */
	public void applyRequestHeaders(String serviceName, FeignAuthProperties.Service service,
			String requestPath, RequestTemplate template) {
		Assert.notNull(template, "template must not be null");

		Map<String, String> staticHeaders = service.getAuth().getRequestHeaders();
		// 本方法每个业务请求都会执行一次，而「既没配 request-headers 也没注册定制器」就是默认配置：
		// 这种情况下没有任何 header 要写，直接返回，不分配 HttpHeaders、也不做空遍历
		if (this.customizers.isEmpty() && (staticHeaders == null || staticHeaders.isEmpty())) {
			return;
		}

		HttpHeaders headers = new HttpHeaders();

		// 阶段 1：来自 request-headers 配置的静态 header
		applyStaticHeaders(staticHeaders, headers);

		// 阶段 2：来自 HeaderCustomizer Bean 的动态 header
		if (!this.customizers.isEmpty()) {
			RequestContext context = new RequestContext(serviceName, service, requestPath, template);
			for (HeaderCustomizer customizer : this.customizers) {
				invokeCustomizer(customizer, serviceName, service,
						() -> customizer.customize(context, headers));
			}
		}

		// 合并进 RequestTemplate；header() 是追加语义，因此先清除同名 header（Feign 重试时会再次执行本逻辑）。
		headers.forEach((name, values) -> {
			if (!values.isEmpty()) {
				template.header(name);
				template.header(name, values);
			}
		});
	}

	// ── 令牌请求 ────────────────────────────────────────────────────────

	/**
	 * 构建 OAuth2 令牌 HTTP 请求的 {@link HttpHeaders}。
	 *
	 * <p>阶段 1 读取 {@code FeignAuthProperties.Auth.getTokenRequestHeaders()} 中的映射。
	 * 阶段 2 对每个匹配的定制器调用
	 * {@link HeaderCustomizer#customize(TokenRequestContext, HttpHeaders)}。
	 * <p>例：{@code HttpHeaders headers = manager.buildTokenHeaders("orders", service, client, parameters)}。
	 *
	 * @param serviceName 逻辑服务名
	 * @param service 服务配置
	 * @param client 正在为其申请令牌的 OAuth2 Client
	 * @param parameters 解析后的令牌请求参数（按字段名映射）
	 * @return 装配完成的请求头；保留显式配置或定制器设置的 Content-Type，不设置默认值
	 */
	public HttpHeaders buildTokenHeaders(String serviceName, FeignAuthProperties.Service service,
			FeignAuthProperties.Client client, Map<String, String> parameters) {
		HttpHeaders headers = new HttpHeaders();

		// 阶段 1：来自 token-request-headers 配置的静态 header
		applyStaticHeaders(service.getAuth().getTokenRequestHeaders(), headers);

		// 阶段 2：来自 HeaderCustomizer Bean 的动态 header
		if (!this.customizers.isEmpty()) {
			TokenRequestContext context = new TokenRequestContext(serviceName, service, client, parameters);
			for (HeaderCustomizer customizer : this.customizers) {
				invokeCustomizer(customizer, serviceName, service,
						() -> customizer.customize(context, headers));
			}
		}

		return headers;
	}

	// ── 内部辅助方法 ─────────────────────────────────────────────────────

	/** 写入静态头，忽略空白头名和 {@code null} 值。 */
	private static void applyStaticHeaders(Map<String, String> staticHeaders, HttpHeaders target) {
		if (staticHeaders == null || staticHeaders.isEmpty()) {
			return;
		}
		staticHeaders.forEach((name, value) -> {
			if (StringUtils.isNotBlank(name) && value != null) {
				target.set(name, value);
			}
		});
	}

	/** 仅执行支持该服务的定制器；失败时记录上下文并保留原异常。 */
	private void invokeCustomizer(HeaderCustomizer customizer, String serviceName,
			FeignAuthProperties.Service service, Runnable action) {
		try {
			if (customizer.supports(serviceName, service)) {
				action.run();
			}
		}
		catch (Exception ex) {
			if (log.isErrorEnabled()) {
				log.error("FeignAuth: HeaderCustomizer {} failed for service='{}': {}",
						customizer.getClass().getSimpleName(), serviceName, ex.getMessage(), ex);
			}
			throw ex;
		}
	}

}
