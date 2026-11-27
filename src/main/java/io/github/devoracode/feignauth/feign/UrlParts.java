package io.github.devoracode.feignauth.feign;

import io.github.devoracode.feignauth.support.PathUtils;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;

/**
 * 从有效的 HTTP(S) 请求 URL 提取协议、主机、端口与标准化路径，供鉴权注入和过期令牌处理共用。
 *
 * @author Wenjie Liu
 * @since 2.0.0
 */
@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
final class UrlParts {

	private final String baseUrl;

	private final String requestPath;

	/**
	 * 拆出 URL 的服务地址与请求路径。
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
