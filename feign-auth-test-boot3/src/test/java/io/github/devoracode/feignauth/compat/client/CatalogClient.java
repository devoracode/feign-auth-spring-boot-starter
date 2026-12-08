package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 同一服务内按路径前缀切换 OAuth2 Client 的客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "catalog-client", url = "${feign-auth.services.catalog.base-url}",
		configuration = FeignClientConfig.class)
public interface CatalogClient {

	@GetMapping("/event/run")
	String event();

	@GetMapping("/telemetry/run")
	String telemetry();

	@GetMapping("/other/run")
	String fallback();

}
