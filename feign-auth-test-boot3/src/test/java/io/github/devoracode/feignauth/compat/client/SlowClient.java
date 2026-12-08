package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 取号较慢的服务，用于验证并发下只取一次号。
 *
 * @author devoracode
 */
@FeignClient(name = "slow-client", url = "${feign-auth.services.slow.base-url}",
		configuration = FeignClientConfig.class)
public interface SlowClient {

	@GetMapping("/data")
	String data();

}
