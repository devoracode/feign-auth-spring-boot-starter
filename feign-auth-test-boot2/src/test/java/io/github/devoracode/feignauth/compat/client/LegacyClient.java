package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 老 IdP 客户端：GET 取号且凭据放查询串。
 *
 * @author devoracode
 */
@FeignClient(name = "legacy-client", url = "${feign-auth.services.legacy.base-url}",
		configuration = FeignClientConfig.class)
public interface LegacyClient {

	@GetMapping("/data")
	String data();

}
