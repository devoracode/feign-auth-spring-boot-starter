package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Basic 取号 + 嵌套令牌字段的客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "nested-client", url = "${feign-auth.services.nested.base-url}",
		configuration = FeignClientConfig.class)
public interface NestedClient {

	@GetMapping("/data")
	String data();

}
