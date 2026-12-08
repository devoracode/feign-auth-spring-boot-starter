package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 目标不匹配任何服务配置：验证 fail-on-no-match 的两种行为。
 *
 * @author devoracode
 */
@FeignClient(name = "unmatched-client", url = "${compat.origin}/unmatched",
		configuration = FeignClientConfig.class)
public interface UnmatchedClient {

	@GetMapping("/echo")
	String echo();

}
