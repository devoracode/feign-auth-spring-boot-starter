package io.github.devoracode.feignauth.compat.app;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

/**
 * 完整示例应用：一个普通 Spring Boot 应用，开启 Spring Cloud OpenFeign 后即可使用 starter。
 *
 * @author devoracode
 */
@SpringBootApplication
@EnableFeignClients(basePackages = "io.github.devoracode.feignauth.compat.client")
public class CompatApplication {

}
