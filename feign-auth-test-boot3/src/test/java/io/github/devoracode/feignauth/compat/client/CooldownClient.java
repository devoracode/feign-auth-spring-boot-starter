package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * 用于验证驱逐冷却的客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "cooldown-client", url = "${feign-auth.services.cooldown.base-url}",
		configuration = FeignClientConfig.class)
public interface CooldownClient {

	@GetMapping("/data")
	String read();

	@PostMapping("/data")
	String write();

}
