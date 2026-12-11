package io.github.devoracode.feignauth.feign;

import io.github.devoracode.feignauth.support.PathUtils;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;

/**
 * 从有效的 HTTP(S) 请求 URL 提取协议、主机、端口与标准化路径，供鉴权注入、过期令牌处理和重试策略共用。
 *
 * @author devoracode
 * @since 2.0.0
 */
@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
final class UrlParts {

	/** 请求的协议、主机和显式端口。例：{@code parts.getBaseUrl()}。 */
	private final String baseUrl;

	/** 已归一化的原始路径，不含查询参数。例：{@code parts.getRequestPath()}。 */
	private final String requestPath;

	/**
	 * 拆出 URL 的服务地址与请求路径。
	 * <p>例：{@code UrlParts parts = UrlParts.parse("https://api.example.com/v1");}。
	 * @param url 待拆解的 URL
	 * @return 拆解结果；{@code url} 不含路径段时按根路径处理
	 * @throws IllegalArgumentException URL 无法解析为带主机的 HTTP(S) 地址
	 */
	static UrlParts parse(String url) {
		URI uri = URI.create(url);
		String scheme = uri.getScheme();
		if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
			throw new IllegalArgumentException("Expected an absolute HTTP(S) request URL");
		}
		String baseUrl = scheme + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
		return new UrlParts(baseUrl, PathUtils.normalizeRequestPath(StringUtils.defaultIfEmpty(uri.getRawPath(), "/")));
	}

}
