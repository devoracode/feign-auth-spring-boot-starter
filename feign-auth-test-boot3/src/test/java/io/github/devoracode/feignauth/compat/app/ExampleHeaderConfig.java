package io.github.devoracode.feignauth.compat.app;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.header.HeaderCustomizer;
import io.github.devoracode.feignauth.header.RequestContext;
import io.github.devoracode.feignauth.header.TokenRequestContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

/**
 * 动态 Header 示例：业务请求签名 + 取号请求附加头。
 *
 * @author devoracode
 */
@Configuration(proxyBeanMethods = false)
public class ExampleHeaderConfig {

	@Bean
	public HeaderCustomizer orderSignatureCustomizer() {
		return new HeaderCustomizer() {

			@Override
			public boolean supports(String serviceName, FeignAuthProperties.Service service) {
				return "order".equals(serviceName);
			}

			@Override
			public void customize(RequestContext context, HttpHeaders headers) {
				headers.set("X-Signature", "sig:" + context.getMethod() + ":" + context.getRequestPath());
				headers.set("X-Trace-Id", "trace-123");
			}

		};
	}

	@Bean
	public HeaderCustomizer catalogTokenCustomizer() {
		return new HeaderCustomizer() {

			@Override
			public boolean supports(String serviceName, FeignAuthProperties.Service service) {
				return "catalog".equals(serviceName);
			}

			@Override
			public void customize(TokenRequestContext context, HttpHeaders headers) {
				headers.set("X-App-Id", context.getClient().getId());
			}

		};
	}

}
