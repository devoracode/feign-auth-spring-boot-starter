package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * 用于验证写请求不重放的客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "write-client", url = "${feign-auth.services.write.base-url}",
		configuration = FeignClientConfig.class)
public interface WriteClient {

	@GetMapping("/data")
	String read();

	@PostMapping("/data")
	String write();

}
