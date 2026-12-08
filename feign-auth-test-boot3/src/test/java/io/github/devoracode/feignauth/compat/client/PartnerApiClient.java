package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 同 host 混合认证中的 OAuth2 客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "partner-api-client", url = "${feign-auth.services.partner-api.base-url}",
		configuration = FeignClientConfig.class)
public interface PartnerApiClient {

	@GetMapping("/data")
	String data();

}
