package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * OAuth2 服务客户端：Token 注入、过期重放、错误映射都在这里体现，业务代码不感知鉴权。
 *
 * @author devoracode
 */
@FeignClient(name = "order-client", url = "${feign-auth.services.order.base-url}",
		configuration = FeignClientConfig.class)
public interface OrderClient {

	@GetMapping("/items")
	String items();

	@PostMapping("/items")
	String create();

	@GetMapping("/not-found")
	String notFound();

	@GetMapping("/server-error")
	String serverError();

}
