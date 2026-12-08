package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * API Key 客户端：同一 base-url 下按路径前缀使用不同 Key，其余路径走兜底。
 *
 * @author devoracode
 */
@FeignClient(name = "console-client", url = "${feign-auth.services.console-orders.base-url}",
		configuration = FeignClientConfig.class)
public interface ConsoleClient {

	@GetMapping("/orders/1")
	String orders();

	@GetMapping("/other/1")
	String other();

}
