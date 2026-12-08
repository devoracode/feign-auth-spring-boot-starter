package io.github.devoracode.feignauth.compat.client;

import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 以响应体业务状态码识别过期令牌的客户端。
 *
 * @author devoracode
 */
@FeignClient(name = "biz-client", url = "${feign-auth.services.biz.base-url}",
		configuration = FeignClientConfig.class)
public interface BizClient {

	@GetMapping("/data")
	String data();

}
