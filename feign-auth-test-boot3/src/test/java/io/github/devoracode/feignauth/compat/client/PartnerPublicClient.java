package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 同 host 混合认证中的 API Key 客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "partner-public-client", url = "${feign-auth.services.partner-public.base-url}",
		configuration = FeignClientConfig.class)
public interface PartnerPublicClient {

	@GetMapping("/public/ping")
	String ping();

}
