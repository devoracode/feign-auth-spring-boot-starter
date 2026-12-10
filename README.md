# feign-auth

`feign-auth` 是面向 OpenFeign 的 Spring Boot Starter，为不同第三方 API 统一处理**多服务鉴权自动注入**与**自定义 Header 扩展**：Token 的获取、缓存、注入逻辑集中到配置文件中，业务 FeignClient 统一使用 `FeignClientConfig` 即可；如需注入动态计算的自定义 Header，实现 `HeaderCustomizer` 接口并注册为 Spring Bean 即可。

工程为聚合多模块（`io.github.devoracode:feign-auth`）：核心逻辑在 `feign-auth-core`，自动配置在 `feign-auth-spring-boot-starter`。使用方只需声明 `feign-auth-spring-boot-starter` 一个制品，core 作为传递依赖自动引入。

**本文是本项目的完整使用指南**，覆盖从安装到生产落地的全部内容：

- 每个配置项的类型、默认值、适用范围与**校验时机**（启动期 / 请求期）
- 内部工作机制：匹配算法、取号流程、缓存与锁、过期驱逐与重放
- 按任务组织的场景配方（每条可直接复制）
- 报错索引与分障路径
- 1.x → 2.0.0 升级对照

### 阅读约定

| 约定 | 含义 |
|---|---|
| `feign-auth.services.<name>.auth.token-header` | 完整配置键。`<name>` 是 `feign-auth.services` 下你自己起的逻辑服务名 |
| **常量** | 硬编码在源码里的取值（超时、TTL 上限、冷却窗口等），会随代码变化，以「常量」标注 |
| 报错文案 | 用等宽字体原样给出，可直接复制去日志里搜索 |
| 「启动期」/「请求期」 | 启动期失败 = 应用起不来；请求期失败 = 能启动，调用到才报错。两者的排查方式不同 |

---

## 目录

- [1. 概述](#1-概述)
- [2. 环境要求](#2-环境要求)
- [3. 安装](#3-安装)
- [4. 快速开始](#4-快速开始)
- [5. 配置参考](#5-配置参考)
- [6. 认证方式](#6-认证方式)
- [7. 路由与匹配](#7-路由与匹配)
- [8. Header 注入](#8-header-注入)
- [9. 令牌缓存、并发与过期重放](#9-令牌缓存并发与过期重放)
- [10. 完整示例配置](#10-完整示例配置)
- [11. 场景配方](#11-场景配方)
- [12. 扩展点](#12-扩展点)
- [13. 排障](#13-排障)
- [14. 生产就绪检查清单](#14-生产就绪检查清单)
- [15. 升级到 2.0.0](#15-升级到-200)
- [16. 已知限制](#16-已知限制)
- [附录 A：常量与默认值速查](#附录-a常量与默认值速查)
- [附录 B：术语表](#附录-b术语表)

第一次接入只需读完第 1 ~ 4 章；其余按需查。

---

## 1. 概述

### 1.1 核心特性

- OAuth2 Token 自动获取、缓存与刷新，支持 `GET` / `POST` 两种请求方式
- 客户端凭证发送方式可配置（`client-authentication: auto` / `basic` / `parameters`）：`GET` 默认按 RFC 6749 `client_secret_basic` 走 `Authorization` 头，凭据不落查询串
- API Key 鉴权，支持自定义 Header 名与前缀
- 同一服务可按请求路径前缀匹配不同 OAuth2 Client 凭证
- 同域名下支持多个服务配置，按最长路径前缀优先匹配 + 兜底
- `base-url` 按 `scheme://host:port` 归一化匹配（协议和主机名忽略大小写，省略端口时使用默认端口）。若配置了非根路径，请求路径必须等于该路径或位于其子路径下；剥离基础路径后再匹配 `path-prefixes` 或走兜底。
- 自定义 Token 请求字段名（如 `appId` / `appSecret` 替代 `client_id` / `client_secret`）
- 从 Token 响应中自定义提取字段路径（如 `data.accessToken`），自动解析过期时间
- Token 过期自动驱逐缓存（默认 HTTP 401 / 421 / 423；同一 `{service}:{client}` 的驱逐有 30 秒冷却）。默认重试 `GET`、`HEAD`、`OPTIONS`，也可通过 `feign-auth.retry.post-query-path-prefixes` 放行明确可安全重放的 POST 查询路径，详见[重试与请求重放](#97-重试与请求重放)。
- 支持从响应体中解析业务状态码识别过期令牌（需配置 `response-status-field`，仅对非 2xx 响应生效，详见「过期令牌的识别」）
- 静态固定 Header：在 YAML 中配置 `request-headers`（业务请求）与 `token-request-headers`（Token 请求）
- 动态 Header 注入：实现 `HeaderCustomizer` 接口，按服务维度注入任意动态计算的 Header
- 可插拔缓存机制：支持本地缓存（ConcurrentHashMap）和 Redis 缓存，自动清理过期 Token
- 可插拔锁机制：支持本地锁（按 key 的公平 ReentrantLock）和 Redis 分布式锁，防止并发请求重复获取 Token
- 无匹配服务时默认快速失败（抛 `FeignAuthConfigurationException`），可配置 `feign-auth.fail-on-no-match: false` 回退为 WARN 后放行

### 1.2 概念模型

理解五个对象之间的关系，配置项就不用死记了：

```
feign-auth
└── services                ← 逻辑服务名（你自己起），匹配的依据是 base-url + 路径，不是名字
    └── <name>
        ├── base-url        ← 决定「这个服务管哪些请求」：scheme://host:port 相同即同一组候选
        └── auth            ← 这个服务「怎么鉴权」
            ├── type        ← oauth2（取号）| api-key（固定值）
            ├── clients[]   ← 仅 oauth2：一组客户端凭证，按 path-prefixes 路由
            │   ├── id / secret / grant-type
            │   └── path-prefixes  ← 没有此项 = 该服务的默认凭证
            ├── path-prefixes  ← 仅 api-key：生效的路径前缀，没有此项 = 该 base-url 下的兜底
            └── value / header-name  ← 仅 api-key
```

| 对象 | 作用 | 出现在 |
|---|---|---|
| **服务（Service）** | 一个对外 API 的鉴权配置单元。由 `base-url` 的 authority + 路径前缀决定命中范围 | 缓存键前缀、日志、`HeaderCustomizer#supports` |
| **客户端凭证（Client）** | 一组 `id` / `secret`。一个服务下可有多组，按路径前缀路由 | 缓存键后半段、取号请求参数 |
| **兜底（Fallback）** | 路径前缀都不命中时使用的那一项。服务级兜底受 `base-url` 的路径范围限制 | 服务级（api-key 无前缀）/ 客户端级（oauth2 有默认凭证） |
| **缓存键** | `{服务名}:{clientId}`，令牌按它存取 | 本地 Map 与 Redis 共用 |
| **重放（Replay）** | 令牌过期并成功清缓存后，由重试器决定是否把请求再发一次 | `ErrorDecoder` + Feign `Retryer` |

> **服务名与 `@FeignClient(name=...)` 没有任何绑定关系。** 服务名只用于配置引用、缓存键、日志与定制器。真正决定「哪个请求用哪套配置」的是 **base-url 的 authority + 路径前缀**。

### 1.3 一次请求的处理流程

```
Feign 业务请求
   │
   ├─▶ RequestInterceptor（正向）
   │     1. 按本次实际请求 URL 提取服务地址和请求路径；模板还没有绝对地址时才用声明的 target 补全
   │     2. ServiceMatcher：authority 和基础路径过滤 → 最长 path-prefixes → 最具体的兜底
   │     3. 选定服务后：OAuth2 选 Client / API Key 直接取 value
   │     4. OAuth2 → TokenFetcher：查缓存 → 未命中则加锁二次检查 → 取号 → 写缓存
   │     5. 写认证 Header（token-prefix + 值）
   │     6. HeaderManager：叠加静态 request-headers 与 HeaderCustomizer 动态 Header
   │
   ├─▶ 远端响应（非 2xx）
   │     ErrorDecoder → FeignAuthStatusHandler
   │     1. 从最终请求 URL 反推 base-url 与路径（与正向同一口径）
   │     2. 判定是否为「令牌过期」：HTTP 码命中 expired-token-statuses
   │        或（OAuth2 且配了 response-status-field）响应体字段值命中
   │     3. 命中 → 驱逐缓存：
   │          驱逐成功 → 抛 RetryableException → 由 Feign Retryer 决定是否重放
   │          冷却期内/缓存已空 → 抛不可重试的 FeignAuthTokenException
   │     4. 未命中 → 抛 FeignAuthTokenException（继承 FeignException，带真实状态码与请求信息）
   │
   └─▶ 远端响应（2xx）→ 正常返回
```

**关键点：正向与反向的路径归一化口径必须完全一致**，否则 4xx 时匹配不到同一个服务，表现为「注入了令牌却不驱逐、不重放」。这是 `feign-auth` 内部统一走 `PathUtils.normalizeRequestPath` 的原因。

### 1.4 适用范围

**适合：**

- 第三方 API 的 OAuth2 `client_credentials` 取号（机器对机器）
- 固定 API Key 注入
- 同一网关下按路径区分多套凭证
- 需要「令牌过期自动换号并重试」的场景

**不适合：**

- 需要用户授权码、刷新令牌、密码模式等**交互式授权流程**——`feign-auth` 只实现 `client_credentials`
- 需要按请求体内容、Header 值等非路径维度路由
- 服务发现（负载均衡名）场景：匹配依赖 target 的真实 `scheme://host:port`，用 `name` 而不给 `url` 时通常匹配不上（见 [7.5](#75-未匹配与非法配置)）
- 已经在用 Feign 拦截器且自建了完整令牌体系的项目——直接用现成方案更省事

---

## 2. 环境要求

| 项 | 要求 | 说明 |
|---|---|---|
| Java | 8+ | `feign-auth` 产物以 `source/target 1.8` 编译；Boot 3 运行需 JDK 17+ |
| Spring Boot | 2.2.x ~ 3.5.x | 依赖管理基线 2.2.5；自动配置同时注册 `spring.factories`（≤2.6）与 `AutoConfiguration.imports`（2.7+）；Boot 3 需 JDK 17 |
| OpenFeign | 使用方自行引入 | 建议通过对应的 Spring Cloud BOM 引入 `spring-cloud-starter-openfeign` 以统一版本；`feign-core` 是 `feign-auth-core` 的 optional 编译依赖，不向下传递 |
| Apache HttpClient 4.x | `feign-auth-core` 传递引入 | 仅用于 OAuth2 取号，不需要你声明 |
| SLF4J | `feign-auth-core` 传递引入 API | 日志由应用配置的 SLF4J 实现输出，`feign-auth` 不额外引入日志实现 |
| Spring Data Redis | 仅 `provider: redis` 时需要 | 对 `spring-boot-starter-data-redis` 是 `optional`，**不传递**；Boot 2.x 连接键为 `spring.redis.*`，Boot 3 为 `spring.data.redis.*` |

只用默认的 `cache.provider: local` 时，classpath 上不需要任何 Redis 依赖。

---

## 3. 安装

工程结构（聚合 POM `io.github.devoracode:feign-auth`）：

| 模块 | 内容 | 使用方是否需要声明 |
|---|---|---|
| `feign-auth-core` | 服务匹配、OAuth2 取号、令牌缓存、锁与 Feign 拦截 | 否，随 starter 传递引入 |
| `feign-auth-spring-boot-starter` | 自动配置入口（`spring.factories` / `AutoConfiguration.imports`） | **是**，唯一需要声明的制品 |
| `feign-auth-test-boot2` / `feign-auth-test-boot3` | 可运行的兼容性示例，只有测试代码 | 否，不发布 |

### 3.1 Maven

```xml
<dependency>
    <groupId>io.github.devoracode</groupId>
    <artifactId>feign-auth-spring-boot-starter</artifactId>
    <version>2.1.0</version>
</dependency>

<!-- OpenFeign：使用方自行提供 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-openfeign</artifactId>
</dependency>

<!-- 仅 cache.provider: redis 需要 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

### 3.2 Gradle

```groovy
implementation 'io.github.devoracode:feign-auth-spring-boot-starter:2.1.0'
implementation 'org.springframework.cloud:spring-cloud-starter-openfeign'

// 仅 provider: redis 需要
implementation 'org.springframework.boot:spring-boot-starter-data-redis'
```

`spring-cloud-starter-openfeign` 不写 `<version>` 的前提是工程已 import Spring Cloud BOM。若未 import，按下表填一个具体版本（表的来源见 [Spring Cloud](https://spring.io/projects/spring-cloud/) 官方版本说明）：

| Spring Boot | Spring Cloud release train | `spring-cloud-starter-openfeign` |
|---|---|---|
| 2.2.x、2.3.x | `Hoxton` | 2.2.x |
| 2.4.x、2.5.x | `2020.0.x` | 3.0.x |
| 2.6.x、2.7.x | `2021.0.x` | 3.1.x |
| 3.0.x、3.1.x | `2022.0.x` | 4.0.x |
| 3.2.x、3.3.x | `2023.0.x` | 4.1.x |
| 3.4.x | `2024.0.x` | 4.2.x |
| 3.5.x | `2025.0.x` | 4.3.x |

> 构建基线：core 与 starter 用 Spring Boot 2.2.5.RELEASE + feign-core 10.7.4 编译，产物为 Java 8 字节码，同一条制品同时支持 Boot 2.x / 3.x；两个测试模块各自锁定 BOM（Boot 2.7.18 + feign 11.10、Boot 3.2.4 + feign 13.6），用本地 mock HTTP 服务跑完整的取号、鉴权与重试流程。CI 分三条腿：默认组合的全量单元测试（JDK 17），以及 JDK 8 × Boot 2.2–2.7、JDK 17 × Boot 3.0–3.5 两条逐个小版本切换的兼容矩阵（Spring Cloud 按官方兼容关系配对）。Redis 连接键 2.x 为 `spring.redis.*`、3.x 为 `spring.data.redis.*`。

本地 `mvn test` 默认不需要 Redis。若要运行这条集成测试，先在 `127.0.0.1` 启动独立的测试 Redis，再指定端口（示例为 `16399`）。测试只清理本次运行创建的键。

```bash
mvn -pl feign-auth-spring-boot-starter -am test \
  "-Dtest=FeignRedisIntegrationTest" \
  -Dsurefire.failIfNoSpecifiedTests=false \
  "-Dfeign-auth.test.redis-port=16399"
```

### 3.3 确认依赖真的进来了

```bash
mvn dependency:tree -Dincludes=io.github.devoracode
```

应输出 `io.github.devoracode:feign-auth-spring-boot-starter:jar:2.1.0`、它传递依赖的 `io.github.devoracode:feign-auth-core`，以及 `org.apache.httpcomponents:httpclient`（取号用的，不需要你声明）。

### 3.4 安装后如何确认生效

项目启动后，容器中应存在以下 Bean（`provider: local` 时）：

| Bean | 类型 | 作用 |
|---|---|---|
| `feignAuthAutoConfiguration` | 配置类 | 自动配置入口 |
| `serviceMatcher` | `ServiceMatcher` | 按 base-url + 路径匹配服务 |
| `oAuth2ClientMatcher` | `OAuth2ClientMatcher` | 服务内选 OAuth2 Client |
| `headerManager` | `HeaderManager` | Header 注入管线 |
| `tokenStore` | `LocalTokenStore` | 令牌缓存 |
| `lockProvider` | `LocalLockProvider` | 单实例并发控制 |
| `oAuth2TokenRequestClient` | `OAuth2TokenRequestClient` | 真正发取号请求的 HTTP 客户端 |
| `tokenFetcher` | `TokenFetcher` | 取号、缓存、驱逐 |

> `FeignClientConfig` 本身是逐个 `@FeignClient` 子上下文里的配置类，**不在主容器中**。它注册的 `RequestInterceptor` / `ErrorDecoder` / `Retryer` 只作用于挂了它的客户端。`ErrorDecoder` 与 `Retryer` 都带 `@ConditionalOnMissingBean(CURRENT)`：在同一 `@FeignClient(configuration = ...)` 里声明同类型 Bean 即可接管，自定义配置类要排在 `FeignClientConfig` **之前**。

### 3.5 完整示例工程

`feign-auth-test-boot2` 与 `feign-auth-test-boot3` 是可运行的 Spring Boot 使用示例（只有测试代码，不发布）：前者锁定 Boot 2.7.18 + Spring Cloud 2021.0.8，后者锁定 Boot 3.2.4 + Spring Cloud 2023.0.1。示例包含一个 `@SpringBootApplication`、一组 `@FeignClient(configuration = FeignClientConfig.class)` 客户端，以及覆盖多场景的 `application.yml`；第三方端点由内置的 `MockPlatform`（`com.sun.net.httpserver`）模拟，不依赖外网。

覆盖场景：

- **OAuth2**：默认 POST JSON、表单编码 + 自定义字段名（`appId`/`appSecret`）、GET + 查询串凭据、Basic 取号、嵌套 `token-field`、多 Client 按路径前缀路由与默认 Client
- **API Key**：自定义头名与前缀；同 base-url 的「最长前缀 + 兜底」；同 host 混合 API Key 与 OAuth2
- **Header**：静态 `request-headers`、业务请求 `HeaderCustomizer`（签名）、取号请求 `HeaderCustomizer`
- **令牌生命周期**：缓存复用、过期驱逐 + GET 重放、写请求不重放、响应体业务状态码识别过期、30 秒驱逐冷却
- **其他**：并发下只取一次号、404/500 映射为 `FeignAuthTokenException`、未匹配快速失败与 `fail-on-no-match=false` 放行、data-redis 缺省时仍用本地缓存
- **Redis**（需真实 Redis，由 `-Dfeign-auth.test.redis-port` 开关）：共享令牌与锁释放

运行方式（工程根目录）：

```bash
mvn -pl feign-auth-test-boot2 -am test
JAVA_HOME=<JDK 17 路径> mvn -pl feign-auth-test-boot3 -am test
```

---

## 4. 快速开始

### 4.1 最小配置

写到 `src/main/resources/application.yml`。`feign-auth` 是**根键**，必须顶格——它和 `spring:`、`server:` 同一层：

```yaml
feign-auth:
  services:
    order:
      base-url: https://api.example.com
      auth:
        type: oauth2
        token-url: https://api.example.com/oauth/token
        clients:
          - id: my-client
            secret: my-secret
```

只要 `base-url`、`auth.type`、`token-url`、`clients[].id/secret` 四项配齐，其余全部走默认值。密钥请用占位符从环境变量注入，不要写进代码库：

```yaml
secret: ${ORDER_SECRET}
```

### 4.2 声明 FeignClient

```java
import io.github.devoracode.feignauth.feign.FeignClientConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(
    name = "order-client",
    url = "${feign-auth.services.order.base-url}",
    configuration = FeignClientConfig.class
)
public interface OrderFeignClient {

    @GetMapping("/api/orders/{orderId}")
    String getOrder(@PathVariable("orderId") String orderId);
}
```

四个要点：

1. **`configuration = FeignClientConfig.class` 不能漏。** 漏了以后请求照样发出去，但不带认证 Header、也不会做过期重放，典型现象是对端一直回 401 而日志里一条 `FeignAuth` 都没有。`FeignClientConfig` 由 `feign-auth-core` 提供（随 starter 传递引入），不需要自己写。
2. **`url` 用 `${feign-auth.services.<name>.base-url}` 引用**，避免域名写两处对不上。直接写死也可以，但必须与 `base-url` 的协议、端口、路径完全一致。
3. **占位符键名拼错不会编译报错**。如果启动时没有拦住未解析的 `${...}`，首次调用会因无效目标地址失败（`cannot resolve a valid HTTP(S) request URL`），不会回退到其他服务的凭证。
4. **启动类忘了 `@EnableFeignClients`**，否则注入客户端时启动报 `NoSuchBeanDefinitionException`（与 `feign-auth` 无关）。接口不在启动类所在包时写 `@EnableFeignClients(basePackages = "com.acme.feign")`。

### 4.3 业务代码完全不感知 token

```java
@Service
public class OrderService {

    private final OrderFeignClient orderFeignClient;

    public OrderService(OrderFeignClient orderFeignClient) {
        this.orderFeignClient = orderFeignClient;
    }

    public String query(String orderId) {
        return this.orderFeignClient.getOrder(orderId);
    }
}
```

### 4.4 验证接入

打开 DEBUG 日志（与 `feign-auth` 顶格同级）：

```yaml
logging:
  level:
    io.github.devoracode.feignauth: DEBUG
```

第一次调用会看到两行：

```text
INFO  io.github.devoracode.feignauth.oauth2.TokenFetcher : FeignAuth [oauth2] fetching new token for service='order', clientId='my-client'
DEBUG io.github.devoracode.feignauth.feign.FeignAuthRequestInterceptor : FeignAuth [oauth2] service='order' header='x-token' path=/api/orders/1
```

**跑通的三条标准：**

1. 日志里出现过 `fetching new token`；
2. 没有任何 `FeignAuth` 开头的 WARN / ERROR；
3. 对端返回 2xx，业务方法拿到正常返回值。

第二次及以后的调用只剩 DEBUG 那行——令牌命中缓存，不再取号。

> `feign-auth` 的日志**不会打印令牌或密钥内容**。想核对发出去的 Header 值，需要本机抓包或让对端回显。

### 4.5 先绕开 feign-auth，验证凭证本身能不能拿到

怀疑配置对不对之前，先用 curl 手工取一次号，把「凭证/端点问题」和「`feign-auth` 配置写法问题」分开。默认写法（`method: post`，请求体是 JSON）对应：

```bash
curl -s -X POST "https://api.example.com/oauth/token" \
  -H "Content-Type: application/json" \
  -d '{"grant_type":"client_credentials","client_id":"my-client","client_secret":"my-secret"}'
```

对方要求表单编码时（配了 `token-request-headers.Content-Type: application/x-www-form-urlencoded`）：

```bash
curl -s -X POST "https://api.example.com/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  --data-urlencode "grant_type=client_credentials" \
  --data-urlencode "client_id=my-client" \
  --data-urlencode "client_secret=my-secret"
```

对方要求 Basic（配了 `client-authentication: basic`）：

```bash
curl -s -X POST "https://api.example.com/oauth/token" \
  -u "my-client:my-secret" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=client_credentials"
```

响应里出现 `access_token` 说明凭证、端点、认证方式都对，问题一定出在 YAML 写法上；出现 `error=invalid_client` 就先去核对凭证，别改 `feign-auth` 配置。

---

## 5. 配置参考

### 5.1 键结构总览

```yaml
feign-auth:                          # 根键，顶格
  fail-on-no-match: true             # 全局
  cache:                             # 全局
    provider: local
    redis:
      mode: lua
      key-prefix: "feign-auth:"
      lock-max-retries: 60
      lock-ttl-seconds: 30
      lock-wait-timeout: 10s
  http:                              # 全局
    connect-timeout: 5s
    connection-request-timeout: 5s
    socket-timeout: 10s
    max-total: 200
    default-max-per-route: 50
  retry:                             # 业务 Feign 请求重试，全局
    post-query-path-prefixes:        # 默认空列表
      - /api/query
      - /api/search
  services:                          # Map：逻辑服务名 → 服务配置
    <name>:
      base-url: https://api.example.com
      auth:
        type: oauth2                 # oauth2 | api-key
        # —— OAuth2 专用 ——
        token-url: https://api.example.com/oauth/token
        method: post                 # post | get
        client-authentication: auto  # auto | basic | parameters
        token-header: x-token
        token-field: data.accessToken
        token-expires-in-seconds: 1800
        expire-ahead-seconds: 60
        expired-token-statuses: [401, 421, 423]
        response-status-field: code
        request-fields:
          client-id: client_id
          client-secret: client_secret
          grant-type: grant_type
        clients:
          - id: my-client
            secret: my-secret
            grant-type: client_credentials
            path-prefixes: [/api/orders]
        # —— API Key 专用 ——
        # value: sk-xxxxxxxx
        # header-name: Authorization
        # path-prefixes: [/api/orders]
        # —— 通用 ——
        token-prefix: "Bearer "
        request-headers: {}
        token-request-headers: {}
```

### 5.2 全局键

| 配置键 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `feign-auth.fail-on-no-match` | boolean | `true` | 请求未匹配到任何服务时是否快速失败，见 [7.5](#75-未匹配与非法配置) |
| `feign-auth.cache` | 对象 | — | 令牌缓存与锁，见 [5.7](#57-cache) |
| `feign-auth.http` | 对象 | — | 取号 HTTP 客户端，见 [5.8](#58-http) |
| `feign-auth.retry.post-query-path-prefixes` | List\<String\> | 空 | 允许重放的 POST 查询路径前缀。每个前缀按完整请求路径匹配，默认保持 POST 不重放 |

**POST 查询重试白名单**

HTTP 方法本身无法表达 POST 是否只读，因此需要由业务显式列出可安全重放的路径：

```yaml
feign-auth:
  retry:
    post-query-path-prefixes:
      - /api/query
      - /api/search
```

- `GET`、`HEAD`、`OPTIONS` 始终沿用默认重试策略。
- `POST` 只有最终请求路径等于白名单前缀，或位于其子路径下时才允许重试。例如 `/api/query` 会命中 `/api/query` 和 `/api/query/orders`，不会命中 `/api/query-admin`。
- `PUT`、`PATCH`、`DELETE` 仍不会重试。
- 白名单为空时行为与 2.1.0 一致，所有 POST 都不重试。配置 `/` 可显式放行全部 POST，使用前应确认所有接口都可安全重放。
- 该配置作用于使用 `FeignClientConfig` 的客户端。客户端子上下文若注册了自定义 `Retryer`，仍以自定义 `Retryer` 为准。

`fail-on-no-match` 的两种行为：

- `true`（默认）：抛出 `FeignAuthConfigurationException`，请求**不会发出**。异常信息里列出当前已配置的服务清单（`名称 -> base-url`）与修正指引。
- `false`：每个未匹配的请求记录一条 WARN 后**不带鉴权 Header 放行**。

无论取值如何，**命中了服务但 `auth` 缺失或 `auth.type` 非法时始终快速失败**——这类配置笔误不应静默放行未鉴权请求。

```yaml
feign-auth:
  fail-on-no-match: false   # 仅在迁移期/灰度期使用，未鉴权请求会被真实发出
```

### 5.3 服务键

| 配置键 | 类型 | 必填 | 含义 |
|---|---|---|---|
| `feign-auth.services.<name>.base-url` | String | 匹配所必需 | 服务基础 URL；有效请求 URL 必须匹配其 `scheme://host:port` 和配置的基础路径。必须是非空的、带 scheme 与 host 的 http(s) 绝对地址，否则**启动期**按非法值拒绝 |
| `feign-auth.services.<name>.auth` | 对象 | OAuth2 / API Key 均必需 | 鉴权配置，见 [5.4](#54-auth-键) |

**`base-url` 规则：**

- 比较的是 **authority**：`scheme` 与 `host` 忽略大小写，省略端口时补默认端口（`http`→80，`https`→443），因此 `https://api.x.com` 与 `HTTPS://API.X.COM:443` 等价。
- `base-url` 携带的路径（如 `https://api.x.com/v1`）限定**匹配范围**：仅 `/v1` 和 `/v1/` 下的路径可使用该服务的凭证。匹配后剥离基础路径，再判断 `path-prefixes` 或兜底。省略路径或写根路径 `/` 则不限制目录。
- 支持的写法：`https://api.x.com`、`https://api.x.com/v1`、`https://api.x.com/v1/`、`http://localhost:8080`。
- 不可解析的写法（如缺少协议名的 `api.x.com`）**永远匹配不上**，请求期以 `no service config matched` 失败。
- 服务名建议只使用字母、数字、短横线（Map 键名）。

### 5.4 `auth` 键

这一层同时承载 OAuth2 与 API Key 的配置，未使用的字段会被忽略。

| 配置键 | 类型 | 默认值 | 适用 | 含义 |
|---|---|---|---|---|
| `type` | String | 无 | 通用 | `oauth2` 或 `api-key`，忽略大小写；缺失/拼错则请求期快速失败 |
| `token-url` | String | 无 | OAuth2 | 令牌端点 URL，**建议 HTTPS** |
| `method` | String | `post` | OAuth2 | 取号用的 HTTP 方法：`post` / `get`（大小写不敏感） |
| `client-authentication` | String | `auto` | OAuth2 | 凭证发送方式：`auto` / `basic` / `parameters` |
| `token-header` | String | `x-token` | OAuth2 | 业务请求中写入令牌的 Header 名 |
| `header-name` | String | `Authorization` | API Key | 业务请求中写入密钥的 Header 名 |
| `token-prefix` | String | 空 | 通用 | 拼接在 Header 值前面的前缀，如 `"Bearer "`；纯空白视为未配置 |
| `value` | String | 无 | API Key | 固定密钥值 |
| `expire-ahead-seconds` | long | `60` | OAuth2 | 提前多少秒刷新令牌；必须 ≥ 0，且不得大于令牌有效期能支撑的范围（超出时生效 TTL 抬到寿命的 1/10 并打 WARN） |
| `token-field` | String | 无 | OAuth2 | 从令牌响应提取 access token 的点分路径 |
| `token-expires-in-seconds` | Long | 无 | OAuth2 | 显式指定令牌 TTL（秒）；设置时必须 > 0 |
| `expired-token-statuses` | List\<Integer\> | `[401, 421, 423]` | OAuth2 | 触发令牌驱逐的状态码；是否重放由 `Retryer` 决定 |
| `response-status-field` | String | 无 | OAuth2 | 当 HTTP 码不命中时，从响应体读取业务状态码的字段路径 |
| `path-prefixes` | List\<String\> | 空 | **仅 API Key** | 该 API Key 服务生效的路径前缀；为空即兜底 |
| `clients` | List | 空 | OAuth2 | 客户端凭证列表，至少一个 |
| `request-fields` | 对象 | 默认字段名 | OAuth2 | 自定义取号请求字段名，见 [5.6](#56-request-fields) |
| `request-headers` | Map | 空 | 通用 | 每个业务请求都会带上的静态 Header |
| `token-request-headers` | Map | 空 | OAuth2 | 每个取号请求都会带上的静态 Header；`Content-Type` 还决定请求体编码 |

**`type` 的取值**

- `oauth2`：取号并注入 token。
- `api-key`：直接注入 `value`。
- 其他值（`oauth`、`apikey`）或空白：请求命中该服务时抛 `FeignAuthConfigurationException`，**不受 `fail-on-no-match` 影响**。

**`path-prefixes` 的归属**

`auth.path-prefixes` **只对 `api-key` 生效**。OAuth2 的路径路由配在 `auth.clients[].path-prefixes` 上；写在 OAuth2 的 `auth.path-prefixes` 下不会生效。

**Header 名如何决定**

| 认证类型 | 使用的键 | 默认值 |
|---|---|---|
| OAuth2 | `token-header` | `x-token` |
| API Key | `header-name` | `Authorization` |

即：API Key 取 `header-name`（空白则 `Authorization`），其余取 `token-header`（空白则 `x-token`）。OAuth2 服务配 `header-name` **无效**。

**`token-prefix`**

对两种认证类型都生效，直接字符串拼接，不做 trim。**纯空白前缀与未配置同义**（不会拼出多余空格）；非空白前缀原样保留，所以 `"Bearer "` 的尾随空格必须保留：

```yaml
token-prefix: "Bearer "     # 结果为 Authorization: Bearer eyJ...
```

含空格时务必加引号——YAML 不带引号会去掉末尾空格，前缀变成 `Bearer`，最终 Header 是 `BearereyJhbGc...`。

### 5.5 `auth.clients[]`

| 配置键 | 类型 | 必填 | 默认值 | 含义 |
|---|---|---|---|---|
| `id` | String | OAuth2 取号必需 | 无 | OAuth2 client id |
| `secret` | String | OAuth2 取号必需 | 无 | OAuth2 client secret |
| `grant-type` | String | 否 | `client_credentials` | 授权类型；是否真的发送见 [6.4](#64-取号参数与-grant-type) |
| `path-prefixes` | List\<String\> | 否 | 空 | 该 Client 生效的路径前缀；为空即默认 Client |

规则：

- 一个服务至少要有一个 Client，否则请求期抛 `No OAuth2 clients configured for service: <name>`。
- 有 `path-prefixes` 的 Client 按**最长前缀**竞争，与配置顺序无关；只有最终最长前缀并列时，才抛 `Multiple OAuth2 clients matched requestPath=...`。
- **没有 `path-prefixes` 的 Client 是默认 Client**，只在所有带前缀的 Client 都没命中时使用。
- 默认 Client 最多一个，配两个会抛 `Multiple default OAuth2 clients configured for service: <name>`。
- 每个 Client 独立缓存，缓存键是 `{服务名}:{clientId}`。

### 5.6 `request-fields`

用于对接使用非标准字段名的 IdP（如 `appId` / `appSecret`）。

| 配置键 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `client-id` | String | `client_id` | 请求中 client id 的字段名 |
| `client-secret` | String | `client_secret` | 请求中 client secret 的字段名 |
| `grant-type` | String | `grant_type` | 请求中 grant type 的字段名（仅在自定义字段名场景生效） |

字段名同时用于**剥离凭据**：走 Basic 认证时，`feign-auth` 用同一份字段名口径从参数表里移除凭据，因此改名后两侧依然对齐。

空白（`""` / 纯空格）与未配置同义，回退到上表的默认字段名——否则会拼出空参数名，IdP 收不到 `client_id`。`clients[].grant-type` 为空白时同样回退到 `client_credentials`。

### 5.7 `cache`

| 配置键 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `provider` | String | `local` | 缓存与锁的实现：`local` 或 `redis`（忽略大小写） |
| `redis.mode` | String | `lua` | 同时选择 Redis 锁和 Token 缓存实现。可选 `lua` 或 `commands`，忽略大小写 |
| `redis.key-prefix` | String | `feign-auth:` | Redis 键前缀（命名空间）；不能为 `null`。实现会自行拼 `token:` 与 `lock:`，前缀里不要重复这两个后缀 |
| `redis.lock-max-retries` | int | `60` | 获取 Redis 锁失败后的最大重试次数；`0` 表示只尝试一次 |
| `redis.lock-ttl-seconds` | long | `30` | 成功获取 Redis 锁后的租期，单位为秒；必须大于 `0`。应不小于三个 HTTP 超时之和（取号的最坏耗时），否则启动时告警 |
| `redis.lock-wait-timeout` | Duration | `10s` | 获取 Redis 锁的最长等待时间；必须 ≥ 1ms。本地锁固定等待 10 秒，不受此项影响 |

`feign-auth.cache.provider` 只接受 `local` 与 `redis`（**不区分大小写**，与 Spring `@ConditionalOnProperty` 的匹配口径一致）；拼错或配成空值时启动即抛 `FeignAuthConfigurationException` 并给出实际值。否则两组 Bean 的装配条件都不成立，报错只会指向「没有 RedisConnectionFactory」这一与根因无关的方向。

**Redis Key 格式**：

| 类型 | Key 格式 | 示例 |
|---|---|---|
| Token 缓存 | `{key-prefix}token:{serviceName}:{clientId}` | `feign-auth:token:order-service:my-client` |
| 分布式锁 | `{key-prefix}lock:{serviceName}:{clientId}` | `feign-auth:lock:order-service:my-client` |

Redis Cluster 中，原锁键与 Token 键不同槽时，锁键改用 `lock-slot:` 命名空间与 Token 键同槽。此类集群升级时需统一切换实例版本，混合版本会各用一把锁。

#### Redis 无 Lua 模式

Redis 服务禁用脚本和事务时，可以显式启用普通命令实现。

```yaml
feign-auth:
  cache:
    provider: redis
    redis:
      mode: commands
```

`lua` 模式原子完成持有者校验与写入、比对解锁、比对清理和驱逐冷却。`commands` 模式使用 `GET`、`SET`、`EXISTS` 和 `DEL`，同一应用的各实例应统一模式。

**`commands` 模式的并发风险**

- 解锁、坏值清理和条件驱逐会先读后删。若锁或 Token 在两条命令之间换了值，旧请求可能误删新值，导致重复取号。
- 刷新写回先检查锁 UUID，再用带 TTL 的 `SET NX` 写 Token。已有缓存值会被保留，但若检查后租约过期且缓存仍为空，迟到的取号结果仍可能抢先写入。
- 驱逐先用 `SET NX` 写入共享冷却标记，再复查并删除。后续删除未完成或 Token 已更新时，冷却标记仍会保留到 TTL 到期，本次驱逐也可能失败。

`key-prefix` 是这两个命名空间的**前缀**：`token:` 与 `lock:` 由实现自行拼接，前缀里再写一遍会叠成 `feign-auth:token:token:...`，且令牌键与锁键会落进同一个命名空间。

存储与锁的实现细节见 [9.2](#92-缓存机制) 与 [9.3](#93-锁机制)。

### 5.8 `http`

只影响 `feign-auth` 内置的**取号** HTTP 客户端，不影响业务 Feign 请求。

| 配置键 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `connect-timeout` | Duration | `5s` | 建立 TCP 连接的超时 |
| `connection-request-timeout` | Duration | `5s` | 从连接池借用连接的等待超时 |
| `socket-timeout` | Duration | `10s` | 读取响应的超时 |
| `max-total` | int | `200` | 连接池最大连接数 |
| `default-max-per-route` | int | `50` | 单路由最大连接数 |

- 三个超时都必须**严格大于 0**，且不能小于 1 毫秒（`0` / 负数 / 不足 1ms 都非法）。Apache HttpClient 把 `0` 解释为「无限等待」，`feign-auth` 不做静默钳制，而是在启动期抛 `FeignAuthConfigurationException` 并点名具体配置键。
- `max-total` 与 `default-max-per-route` 必须 > 0，否则启动期失败。
- 内置客户端已关闭**自动重试**、**3xx 重定向跟随**与 **Cookie 管理**：连接中断/超时直接失败；IdP 返回 3xx 按非 2xx 抛异常，凭证不会随重定向发送到 `Location`；IdP 下发的 `Set-Cookie` 不会被保存或回传——默认 CookieStore 是进程级共享的，否则一个 IdP 的会话 Cookie 会被重放进其他客户端的取号请求。
- 该客户端是容器 Bean，上下文关闭时自动 `close()` 释放连接池。

### 5.9 校验时机矩阵

**启动期校验**（`FeignAuthProperties.afterPropertiesSet()`）：失败即抛 `FeignAuthConfigurationException`，消息以 `FeignAuth: invalid configuration <key>=<value>, ...` 开头。

| 校验项 | 规则 |
|---|---|
| `feign-auth.http.connect-timeout` | 非 null 且 ≥ 1ms |
| `feign-auth.http.connection-request-timeout` | 非 null 且 ≥ 1ms |
| `feign-auth.http.socket-timeout` | 非 null 且 ≥ 1ms |
| `feign-auth.http.max-total` | > 0 |
| `feign-auth.http.default-max-per-route` | > 0 |
| `feign-auth.retry.post-query-path-prefixes` | 不含 null / 空白条目；缺少实际路径段的前缀必须显式写成 `/` |
| `feign-auth.cache.provider` | `local` / `redis`（忽略大小写） |
| `feign-auth.cache.redis.mode` | `lua` / `commands`（忽略大小写）；仅 `provider=redis` 时校验 |
| `feign-auth.cache.redis.lock-wait-timeout` | 非 null 且 ≥ 1ms；仅 `provider=redis` 时校验 |
| `feign-auth.cache.redis.key-prefix` | 非 null；仅 `provider=redis` 时校验 |
| `feign-auth.cache.redis.lock-max-retries` | ≥ 0；仅 `provider=redis` 时校验 |
| `feign-auth.cache.redis.lock-ttl-seconds` | > 0；仅 `provider=redis` 时校验 |
| `feign-auth.services.<name>.auth.expire-ahead-seconds` | ≥ 0 |
| `feign-auth.services.<name>.auth.token-expires-in-seconds` | 若设置则 > 0 |
| `feign-auth.services.<name>.auth.expired-token-statuses` | 不含 null；未配 `response-status-field` 时每项必须在 100–599 |
| `feign-auth.services.<name>.auth.client-authentication` | `auto` / `basic` / `parameters`（忽略大小写） |
| `feign-auth.services.<name>.auth.path-prefixes` | 不含 null / 空白条目；要匹配所有路径请显式写 `/` |
| `feign-auth.services.<name>.auth.clients[i].id` | 同一 OAuth2 服务内已配置的非空白 ID 必须唯一，按原值区分大小写 |
| `feign-auth.services.<name>.auth.clients[i].path-prefixes` | 不含 null / 空白条目；要匹配所有路径请显式写 `/` |
| `feign-auth.services.<name>.base-url` | 非空；带 scheme 与 host 的 http(s) 绝对地址 |

> `client-authentication` **不能为空**：写成 `client-authentication:`（无值）会绑定成 null，启动期按非法值拒绝。

> 多个路径使用同一套凭证时，可以把前缀合并到同一个 Client 的 `path-prefixes`。如果这些路径原本就能落到同一套默认凭证，可以只保留默认 Client。

> `cache.redis.*` 只在 `provider=redis` 时校验。`local` 模式下这些配置不会被任何 Bean 读取，写错也不拦启动。

> `base-url` 是匹配的前提——匹配比较的是 authority（`scheme://host:port`），请求侧必然是带 scheme 与 host 的 http(s) 绝对地址，所以缺了它（或漏写 scheme、用了非 http(s)）这个服务项**永远匹配不到任何请求**。这类配置在启动期就按非法值拒绝，与 `cache.provider` 同一口径：否则使用方只会看到「no service config matched」这条与根因无关的消息。

**请求期才失败**（应用能启动，调用到才暴露）：`auth.type` 缺失/非法、`token-url` 为空、`clients` 为空、`clients[].id`/`secret` 为空、API Key 的 `value` 为空、`method` 非 get/post、`Content-Type` 不支持。

### 5.10 绑定约定

- 推荐 kebab-case（`token-url`、`expire-ahead-seconds`）；Spring Boot 的宽松绑定同时接受 `tokenUrl`、`TOKEN_URL` 等写法。
- `Duration` 支持 `5s`、`500ms`、`1m` 等写法。
- 环境变量：`feign-auth.cache.provider` 对应 `FEIGNAUTH_CACHE_PROVIDER`（Spring 映射时丢掉属性名中的短横线、把 `.` 换成 `_`）。写成 `FEIGN_AUTH_...` **不会**生效。
- IDE 中可自动补全——`feign-auth-core` 打包了 `META-INF/additional-spring-configuration-metadata.json`。

---

## 6. 认证方式

### 6.1 OAuth2 取号流程

1. 业务请求进入拦截器，匹配到服务与 Client（缓存键 `{服务名}:{clientId}`）。
2. 查缓存：命中且未过期 → 直接注入。
3. 未命中 → 在锁内二次检查 → 仍未命中则发取号请求。
4. 解析响应，写入缓存（TTL 见 [6.5](#65-token-响应解析)），注入 Header。

取号请求由内置 Apache HttpClient 发出，路径为 `token-url`：

- `method: post`：参数放请求体，编码由 `token-request-headers` 的 `Content-Type` 决定。
- `method: get`：参数放查询串（`URIBuilder`）。

### 6.2 客户端认证方式（`client-authentication`）

`client_id` / `client_secret` 可以用两种方式发给 IdP：作为取号请求参数（GET 进查询串、POST 进请求体），或按 RFC 6749 §2.3.1 的 `client_secret_basic` 放进 `Authorization: Basic` 头。

| 取值 | `method: get` | `method: post` |
|---|---|---|
| `auto`（默认） | `Authorization: Basic base64(form(id):form(secret))` | 凭证作为请求参数（请求体） |
| `basic` | `Authorization: Basic ...` | `Authorization: Basic ...` |
| `parameters` | 凭证进查询串 | 凭证进请求体 |

**为什么默认是 `auto` 而不是无条件 Basic**：POST 用户占多数，且不少老 IdP 只认请求体里的 `client_secret`——`auto` 下 POST 的请求体与 1.18 完全一致（不发 `Authorization` 头）。真正会泄密的是 GET：查询串比请求体更容易留痕，IdP 与中间网关/负载均衡的访问日志、APM 与错误采集（不少会记录完整 URL）、Apache HttpClient 的 `httpclient.wire` / `headers` DEBUG 日志都会带上明文密钥，所以 GET 默认改走 Basic。

**实际请求样例**

```text
# method: get + auto（默认）
GET /oauth/token?grant_type=client_credentials
Authorization: Basic base64(form-encode(<client_id>):form-encode(<client_secret>))

# method: get + client-authentication: parameters
GET /oauth/token?grant_type=client_credentials&client_id=<客户端ID>&client_secret=<明文密钥>

# method: post + auto（默认）
POST /oauth/token
Content-Type: application/json
{"grant_type":"client_credentials","client_id":"<客户端ID>","client_secret":"<明文密钥>"}
```

**配套规则：**

- 走 Basic 时只摘掉凭据两个字段（字段名取自 `request-fields`，改名后同样生效），`grant_type` 等其他参数照常发送。
- 已经在 `token-request-headers` 或 `HeaderCustomizer` 里配置了 `Authorization` 时**以你的配置为准**：`feign-auth` 不代发凭据（此时凭据也不会出现在参数里），只在 DEBUG 记一条说明。`post` + `auto` 时凭证仍按参数发送，你设置的 `Authorization` 会原样带到取号请求上。
- Basic 按 RFC 6749 §2.3.1 先将 `client_id` 与 `client_secret` 分别做 UTF-8 `application/x-www-form-urlencoded` 编码，再以 `form(id):form(secret)` 的形式做 Base64；空格编码为 `+`，加号、百分号和冒号编码为 `%2B`、`%25`、`%3A`。
- 显式选择 `parameters` 且 `method: get` 时，凭据会重新回到 URL 中：`feign-auth` 不拦阻，但每次取号记一条 WARN 说明泄露面，便于定位配置来源。

### 6.3 令牌请求体编码

POST 取号的请求体编码由 `token-request-headers` 中的 `Content-Type` 决定（未配置默认 `application/json`）：

| `Content-Type` | 请求体 |
|---|---|
| `application/json`、`text/json`、`*/*+json` 等 JSON 族 | JSON 对象（用 `feign-auth` 自带的固定映射器，不借用容器的 `ObjectMapper`） |
| `application/x-www-form-urlencoded` | UTF-8 表单键值对（RFC 6749 的 token 端点惯例） |
| `application/json;charset=GBK` | JSON，按声明字符集编码 |
| 无法解析的值 | 首次取号时抛 `FeignAuthConfigurationException: Invalid Content-Type in token-request-headers: '<值>'` |
| 既非 JSON 族也非表单 | 首次取号时抛 `FeignAuthConfigurationException: Unsupported OAuth2 token request Content-Type: '<值>'` |

后两种**不会发出头体错配的请求**——请求根本不会发出。

> `Content-Type` 可以来自 YAML，也可以由 `HeaderCustomizer` 的取号请求分支设置；两者最后都会被读取。
>
> **`feign-auth` 不使用业务系统的 `ObjectMapper`**：取号请求体的序列化、令牌响应与错误响应的解析，一律走 `feign-auth` 自带的 `support/JsonUtils`（固定配置的映射器）。业务系统对 `ObjectMapper` 的任何改动（缩进、命名策略、自定义 `Module`）都不会改变发给 IdP 的请求体，也不会改变令牌解析的行为。`feign-auth` 也**不向应用上下文注册任何 `ObjectMapper` Bean**——`context.getBean(ObjectMapper.class)` 只会拿到业务系统自己的（或报缺失）。

### 6.4 取号参数与 `grant-type`

默认字段名：`client_id`、`client_secret`、`grant_type`（值为 `clients[].grant-type`，缺省 `client_credentials`）。

`grant_type` 是否发送由**是否自定义了字段名**与**是否两个值都配了**共同决定：

| `request-fields.client-id` / `client-secret` | `request-fields.grant-type` | `clients[].grant-type` | 实际行为 |
|---|---|---|---|
| 均未配置 | 任意 | 任意（不填即 `client_credentials`） | 用固定字段名 `grant_type` 发送 |
| 至少配置一个 | 已配置 | 已配置 | 用 `request-fields.grant-type` 这个字段名发送其值 |
| 至少配置一个 | 已配置 | 未配置 | **不发送** grant-type 参数 |
| 至少配置一个 | 未配置 | 任意 | **不发送** grant-type 参数 |

即：**一旦自定义了 client-id / client-secret 字段名，`grant-type` 就完全由你显式给出，不会自动补 `client_credentials`，也不会回落到 `grant_type` 这个名字。**

参数值来自 `clients[].id` / `clients[].secret`，均为配置原文。

### 6.5 Token 响应解析

**Token 字段**

- 两种提取方式都只接受非空白字符串或数字（转为字符串）。JSON `null`、布尔值、对象和数组均不是有效令牌。
- 未配置 `token-field`：依次尝试 `access_token` → `accessToken` → `token`，跳过缺失或无效的值；都没有有效值时，报 `Token field not found in response`。
- 配置了 `token-field`：按点分路径逐段下钻，如 `data.accessToken`。
  - 路径**没有**层数上限（与 `expires_in` 的三层搜索不同）。
  - 路径未命中（包括中间段不是对象）或叶值无效时，统一报 `Token field '<配置原值>' not found or blank in response`。
  - `data[0].token` 这类数组下标写法不支持。
  - 查找时会 `trim()`，但异常文案保留配置原值。
  - 显式路径缺失或无效时**不会**回退到默认字段，避免静默拿到另一个令牌。

**过期时间**

- 优先使用 `token-expires-in-seconds`（> 0）。
- 否则从响应 JSON 中逐层查找（最多 3 层）`expires_in` → `expiresIn` → `expire_in` → `expireIn`。
- 都找不到时默认 **7200 秒**（**常量**）。
- 生效 TTL 计算：`refreshIn = max(1, expiresIn - min(expireAheadSeconds, expiresIn - 1))`，保证至少 1 秒，避免 Redis `SETEX` 非法与缓存立即过期。
- 生效 TTL 下限 **令牌存活期的 1/10**（**常量**）：`refreshIn = max(refreshIn, max(1, expiresIn / 10))`。提前刷新窗口不得吃掉超过 9/10 的有效期——否则 TTL 会塌缩到几乎为零，缓存每存活一秒就要重新取号，令牌端点被打爆。
- `expire-ahead-seconds` 大于令牌存活期能支撑的范围时，取号时打一条 **WARN**（同一取值只提醒一次），点名配置键 `feign-auth.services.<name>.auth.expire-ahead-seconds` 与实际数值，提示调小该值。
- TTL 上限 **86400 秒（1 天）**（**常量**）：超长有效期（含把毫秒当秒返回的错误值）一律按 1 天缓存并每日刷新，避免时间戳溢出导致每请求刷新。

**响应体大小与字符集**

- 读取上限 **64 KiB**（**常量**）：只按实际读到的字节累积，**不按 `Content-Length` 预分配**，因此超大错误页或被伪装的超长长度头都无法把堆占用推高到该值以上。
- 2xx 却超过上限：抛 `FeignAuthTokenException: Token response exceeds 65536 bytes, cannot be a valid token response`。
- 非 2xx 超过上限：仍保留 HTTP 状态码，不回显截断后的正文。
- 字符集优先取响应 `Content-Type` 声明的 charset，未声明按 UTF-8。

**非 2xx 响应**

抛 `FeignAuthTokenException`，消息形如：

```text
Token request failed: 401, error=invalid_client
Token request failed: 502
Token request failed: 403
```

仅已知的标准 OAuth2 令牌错误码会出现在消息中；不回显 `error_description` 或响应正文。传输或 JSON 解析失败只保留底层异常类型，不附加原始异常。

### 6.6 凭据与传输安全

**`token-url` 请使用 HTTPS**。配成明文 `http://` 时，`client_secret` 与返回的 access token 都明文过网，同网段中间人可直接取走；客户端凭证一旦泄露，等价于该 Client 的全部权限。`feign-auth` 对明文端点**不告警也不拦阻**，`token-url` 的协议只能由配置自行保证。生产环境须自行确认 `token-url` 为 HTTPS，且未放宽证书校验。

> **已知边界**：`token-url` 缺少协议名时，错误形态取决于写法（首段是否含冒号）——
> - 写成 `127.0.0.1:8080/oauth/token`（首段含冒号）：URI 解析直接失败，GET/POST 都在请求期抛 `FeignAuthConfigurationException: Invalid token-url for service '...'`；
> - 写成 `api.example.com/oauth/token`（首段不含冒号）或 `ftp://api.example.com/...`：URI 能解析但不是可用的 HTTP 地址，失败发生在连接层，抛 `FeignAuthTokenException`，消息只标识底层异常类型。
>
> 排障时先核对 URL 写法。

### 6.7 API Key

```yaml
feign-auth:
  services:
    console:
      base-url: https://api.console.com
      auth:
        type: api-key
        value: sk-xxxxxxxx
        header-name: Authorization
        token-prefix: "Bearer "
        path-prefixes:
          - /api/orders
```

- 请求命中时直接注入 `header-name: token-prefix + value`。
- `value` 为空白时请求期抛 `FeignAuthConfigurationException: API key value is required for service: <name>`。
- `path-prefixes` 为空 → 该服务是其 base-url 下的**兜底**；非空 → 只在这些前缀下生效。
- `path-prefixes` 的每一项必须包含实际路径段；只有显式的 `/` 表示全路径兜底。只含 query（如 `?tenant=orders`）、`/?tenant=orders` 或 `//` 会因缺少路径段而在启动期被拒绝。
- API Key 不涉及取号、缓存、锁、过期判定；相关配置对它无意义。

---

## 7. 路由与匹配

### 7.1 匹配算法

匹配分四步，在**每个业务请求**上执行一次：

1. **按 authority 过滤**——把本次请求的有效 URL 与每个服务的 `base-url` 各自归一化成 `scheme://host:port`：
   - scheme / host 忽略大小写；
   - 省略端口补默认端口（`http`→80，`https`→443）；
   - 路径不参与这一步比较。
2. **按 `base-url` 的路径过滤**——配置为 `https://api.x.com/v1` 的服务只接收 `/v1` 和 `/v1/` 下的请求，不匹配 `/v10` 或其他目录。进入范围后剥掉 `/v1` 再比较前缀，恰好等于 `/v1` 时剩余路径按 `/` 处理。
3. **最长前缀优先**——只在通过上述过滤的候选中计算 `path-prefixes` 命中长度，取最长者。
4. **兜底**——没有任何前缀命中时，在通过过滤的兜底服务中选基础路径最具体的一个。无路径或根路径 `/` 的配置覆盖同一 authority 的所有路径。兜底条件：
   - API Key：`auth.path-prefixes` 为空；
   - OAuth2：`clients` 中存在未配置 `path-prefixes` 的 Client。

**前缀按路径段边界匹配**：`/api/measure` 命中 `/api/measure/1`，**不**命中 `/api/measurement/1`。前缀末尾的 `/` 会被忽略。

Feign 方法传入动态 `URI` 或前置拦截器改写目标时，按改写后的地址匹配，不沿用声明目标的凭证。每次重试先清理本 Starter 上一次注入的请求头，再按本次目标重新匹配；未匹配时仍由 `fail-on-no-match` 决定是否放行。

**歧义处理**

| 情况 | 行为 |
|---|---|
| 命中长度相同且来自不同服务 | 抛 `Multiple services matched requestPath=... for baseUrl=...` |
| 同一服务内命中长度相同且来自不同 Client | 抛 `Multiple OAuth2 clients matched requestPath=... for service=...` |
| 最具体的兜底作用域内有多个兜底（归一化后的 authority 和基础路径相同） | 抛 `Multiple fallback services configured for baseUrl=...` |

### 7.2 服务级路由

同一 host 下按路径前缀区分多个服务配置：

```yaml
feign-auth:
  services:
    order-api:
      base-url: https://gateway.example.com/v1/orders
      auth:
        type: oauth2
        token-url: https://gateway.example.com/oauth/token
        clients: [{ id: order-client, secret: order-secret }]

    user-api:
      base-url: https://gateway.example.com/v1/users
      auth:
        type: oauth2
        token-url: https://gateway.example.com/oauth/token
        token-header: Authorization
        token-prefix: "Bearer "
        clients: [{ id: user-client, secret: user-secret }]
```

target 分别是 `.../v1/orders` 与 `.../v1/users`；两个目录的凭证各自在自己的范围内兜底。旧配置若依赖目录外复用凭证，请为目标目录单独配置服务；仅当凭证确实适用于该 authority 下的所有路径时，才配置无路径或根路径的兜底。

> **拆服务还是拆 Client？** 同一个服务下不同请求路径需要不同 token 时，用**客户端级路由**（[7.3](#73-客户端级路由)）更合适；只有需要不同 `token-url`、不同 `token-header` 等整体配置差异时才拆成多个服务。同一归一化作用域不要重复设置兜底。

### 7.3 客户端级路由

同一服务内按路径前缀路由到不同 OAuth2 凭证：

```yaml
feign-auth:
  services:
    measure:
      base-url: https://api.service-a.com
      auth:
        type: oauth2
        token-url: https://api.service-a.com/oauth/token
        token-prefix: "Bearer "
        clients:
          - id: event-client
            secret: event-secret
            path-prefixes: [/api/measure/event, /api/measure/event2]
          - id: telemetry-client
            secret: telemetry-secret
            path-prefixes: [/api/measure/telemetry]
          - id: default-client          # 没有 path-prefixes → 默认凭证
            secret: default-secret
```

| 请求路径 | 命中的 Client |
|---|---|
| `/api/measure/event/1` | `event-client` |
| `/api/measure/telemetry/x` | `telemetry-client` |
| `/api/measure/other` | `default-client` |

如果 `base-url` 带基础目录（例如 `https://api.service-a.com/v1`），则请求 `/v1/api/measure/event/1` 用 `/api/measure/event/1` 匹配 Client。读取令牌和过期后驱逐缓存使用同一个服务内路径，实际请求 URL 不变。每个 Client 独立缓存，缓存键 `{服务名}:{clientId}`。

升级时，请检查带基础目录的服务：如果旧配置在 `clients[].path-prefixes` 中重复写了基础目录，需去掉这段前缀，否则可能命中默认 Client 或无法匹配。未配置基础目录的服务不受影响。

### 7.4 路径归一化口径

参与匹配的请求路径统一由 `PathUtils.normalizeRequestPath` 归一化：

- 补全开头的 `/`；
- 去掉查询串与 `#` 片段；
- 折叠连续斜杠（`//` → `/`）；
- 去掉末尾斜杠（根路径 `/` 保留）。

鉴权头注入和过期令牌驱逐先按同一口径归一化完整路径。配置的 `base-url` 路径也使用这一口径，例如 `/api//v1` 按 `/api/v1` 匹配。选定服务后，取令牌和驱逐都复用去掉基础目录后得到的路径匹配 Client。

**例外：**`auth.path-prefixes` 与 `clients[].path-prefixes` 里的前缀本身只做 `normalizePath`（补 `/`、去查询串），**不折叠 `//`**——把前缀写成 `/api//measure` 匹配不上已折叠的请求路径。

前缀列表里的 **null / 空白条目在启动期被拒绝**（点名到 `clients[i]` 下标）：它们归一化后与 `/` 同义，一条笔误的空串会让该凭证悄悄匹配所有路径。要匹配所有路径请显式写 `/`。

匹配不对路径做 URL 解码。为避免不同 HTTP 客户端或网关对路径结构的解释不一致，非根目录的服务不匹配含点段、反斜杠或分号的请求路径；对应的百分号编码也不参与这类服务的匹配，包括编码的 `/`。

### 7.5 未匹配与非法配置

| 情况 | 行为 |
|---|---|
| 没有服务同时匹配 authority 和基础路径 | `fail-on-no-match=true` 抛异常；`false` 记 WARN 后不注入鉴权头并放行 |
| 匹配范围内**所有**候选的 `auth` 缺失或 `auth.type` 非法 | 始终抛异常，并在消息里列出所有非法服务 |
| 匹配范围内**部分**候选 `auth` 非法 | 非法项被跳过，其余正常参与匹配（不报错） |
| 匹配范围内没有任何前缀/兜底命中 | 视同「未匹配」，按 `fail-on-no-match` 处理 |

> **服务发现场景**：`@FeignClient` 用 `name` 走负载均衡、没有 `url` 时，target 可能是 `http://服务名`，与配置的 `https://真实域名` authority 不同，通常匹配不上。需要显式配置 `url = "${feign-auth.services.<name>.base-url}"`；或在迁移期临时放开 `fail-on-no-match`（但那样请求不带鉴权）。

---

## 8. Header 注入

支持两种方式：YAML 配置固定 Header，或实现 `HeaderCustomizer` 接口动态注入。

> **本节是可选能力。** 只要认证本身配好了（OAuth2 的 `token-url` + `clients`，或 API Key 的 `value`），下面这些一项都不配，请求照样带上认证 Header 正常发出：
>
> - `request-headers` / `token-request-headers`：默认都是空 Map。
> - `HeaderCustomizer`：容器里没有该 Bean 时不写入任何 Header。
> - 认证 Header 的名字也有默认值（OAuth2 取 `token-header`，空白则 `x-token`；API Key 取 `header-name`，空白则 `Authorization`），只有对端要求别的名字时才需要显式配置。

### 8.1 注入管线与顺序

**业务请求**（`HeaderManager.applyRequestHeaders`）：

1. **静态** `auth.request-headers`：按 Map 写入；名称为空白或值为 `null` 的条目会被跳过。
2. **动态** `HeaderCustomizer`：按 Bean 顺序依次调用 `supports` 为 `true` 的定制器。

**取号请求**（`HeaderManager.buildTokenHeaders`）：

1. 静态 `auth.token-request-headers`；
2. 动态 `HeaderCustomizer#customize(TokenRequestContext, HttpHeaders)`。

> **⚠️ 写入次序：认证 Header 先写，`request-headers` 与定制器后写。** 最终合并进 `RequestTemplate` 时采用「先清除同名 Header 再写入」，所以如果静态 `request-headers` 的键与 `token-header`（OAuth2）或 `header-name`（API Key）同名，**静态值会覆盖认证值**，请求将以静态值发出。这两处不要使用同名键。

> `HeaderCustomizer` 同名也是覆盖：定制器跑在认证头之后（副本头、签名等用法要读到它），合并时又是「先清除同名再写入」。**认证头被顶掉时——静态 `request-headers` 同名、或定制器改写——`feign-auth` 会记一条 WARN**，点名是哪个头、哪个服务；但覆盖方的值**仍然生效**，请求会带着它发出（远端只回 401，本地原本毫无线索）。头名按**大小写不敏感**比较：写 `X-Token` 同样会顶掉 `x-token`。

`request-headers` 与 `token-request-headers` 各管各的，**不会**自动互相带过去，需要两边都带就分别写两份。

> Header 本身不会重复叠加：同名 header 在合并进 `RequestTemplate` 前会先清除旧值。

### 8.2 静态固定 Header

直接在 `auth` 下配置 `request-headers`（业务请求）和 `token-request-headers`（Token 请求）：

```yaml
feign-auth:
  services:
    order:
      base-url: https://api.example.com
      auth:
        type: oauth2
        token-url: https://api.example.com/oauth/token
        request-headers:
          X-App-Id: order-portal
          X-Version: v2
        token-request-headers:
          X-App-Id: order-portal
          Content-Type: application/x-www-form-urlencoded
        clients:
          - id: my-client
            secret: my-secret
```

- `request-headers`：只作用于业务请求。
- `token-request-headers`：只作用于取号请求；其中 `Content-Type` 决定 POST 请求体编码（见 [6.3](#63-令牌请求体编码)）。

### 8.3 动态 Header（`HeaderCustomizer` 接口）

实现 `HeaderCustomizer` 并注册为 Spring Bean，可获取请求上下文做签名、Trace 等动态注入。

**接口定义**

```java
public interface HeaderCustomizer {

    boolean supports(String serviceName, FeignAuthProperties.Service service);

    /** 业务请求：ctx 提供 requestPath、queryParams、method、body 和 template */
    default void customize(RequestContext ctx, HttpHeaders headers) {}

    /** Token 请求：ctx 提供 client、parameters */
    default void customize(TokenRequestContext ctx, HttpHeaders headers) {}
}
```

**`RequestContext` 提供：**

| 方法 | 含义 |
|---|---|
| `getServiceName()` | 逻辑服务名 |
| `getService()` | 该服务的完整配置对象 |
| `getRequestPath()` | 归一化后的请求路径 |
| `getMethod()` | HTTP 方法 |
| `getBody()` | 请求体字节（可能为 null） |
| `getQueryParams()` | 当前查询参数（`Map<String, ?>`，无查询参数时返回空映射） |
| `getTemplate()` | 完整 `RequestTemplate`，可读取查询参数及其他请求内容 |

**`TokenRequestContext` 提供：**

| 方法 | 含义 |
|---|---|
| `getServiceName()` | 逻辑服务名 |
| `getService()` | 该服务的完整配置对象 |
| `getClient()` | 正在为其申请令牌的 Client |
| `getParameters()` | 取号参数（只读） |

**行为约定：**

- 多个定制器按 Spring Bean 自然顺序调用，用 `@Order` 控制：

  ```java
  @Component @Order(1)
  public class TracingCustomizer implements HeaderCustomizer { ... }

  @Component @Order(2)
  public class SignatureCustomizer implements HeaderCustomizer { ... }
  ```

- 同一个定制器可以只覆写需要的那一个重载：业务请求走 `customize(RequestContext, HttpHeaders)`，取号请求走 `customize(TokenRequestContext, HttpHeaders)`。
- `supports` 在取号请求前也会被调用。
- 定制器抛异常时会先记一条 ERROR（含定制器类名与服务名），再把异常原样抛出，请求失败。
- **重试会重复执行定制器**：Feign 重试时拦截器会再跑一遍，HMAC 时间戳 / nonce 会被消耗两次。定制器应保持无副作用。

### 8.4 示例一：为指定服务注入 HMAC 签名

```java
@Component
public class OrderSignatureCustomizer implements HeaderCustomizer {

    private final HmacSigner signer;

    public OrderSignatureCustomizer(HmacSigner signer) {
        this.signer = signer;
    }

    @Override
    public boolean supports(String name, FeignAuthProperties.Service svc) {
        return "order".equals(name);
    }

    @Override
    public void customize(RequestContext ctx, HttpHeaders headers) {
        String sign = signer.sign(ctx.getRequestPath(), ctx.getQueryParams(), ctx.getBody());
        headers.set("X-Timestamp", String.valueOf(System.currentTimeMillis()));
        headers.set("X-Signature", sign);
    }
}
```

### 8.5 示例二：为所有服务透传 Trace ID

```java
@Component
public class TracingCustomizer implements HeaderCustomizer {

    @Override
    public boolean supports(String name, FeignAuthProperties.Service svc) { return true; }

    @Override
    public void customize(RequestContext ctx, HttpHeaders headers) {
        String traceId = MDC.get("traceId");
        if (StringUtils.hasText(traceId)) headers.set("X-Trace-Id", traceId);
    }
}
```

### 8.6 示例三：Token 请求注入额外 Header

```java
@Component
public class TokenHeaderCustomizer implements HeaderCustomizer {

    @Override
    public boolean supports(String name, FeignAuthProperties.Service svc) {
        return "measure".equals(name);
    }

    @Override
    public void customize(TokenRequestContext ctx, HttpHeaders headers) {
        // 可用 ctx.getClient().getId() 获取原始 client id 做签名
        headers.set("X-App-Id", ctx.getClient().getId());
    }
}
```

---

## 9. 令牌缓存、并发与过期重放

### 9.1 缓存键

`{服务名}:{clientId}`。本地缓存与 Redis 都以此为基础；Redis 额外加前缀与 `token:`：

```text
本地：order:my-client
Redis：feign-auth:token:order:my-client
```

因此：

- 同一服务不同 Client 互不干扰；
- 不同服务即使 clientId 相同也互不干扰；
- 改了服务名或 clientId 等于换了一份缓存，旧条目会按 TTL 自然过期。

### 9.2 缓存机制

支持两种缓存实现，通过配置切换：

```yaml
feign-auth:
  cache:
    provider: local  # local | redis，默认 local
    redis:
      key-prefix: feign-auth:
```

| Provider | 实现方式 | 适用场景 |
|---|---|---|
| `local` | ConcurrentHashMap + 懒清理 | 单实例部署 |
| `redis` | Redis + TTL | 多实例部署，共享 Token |

**本地缓存特点：**

- 使用 `ConcurrentHashMap` 存储，线程安全
- 访问过期 Token 时自动清理（懒清理策略），无后台线程；清理只摘掉读到的那个条目（`remove(key, token)`），判断期间并发刷新写入的新令牌不受影响
- 无需额外依赖

**Redis 缓存特点：**

- 利用 Redis TTL 自动过期机制，多实例共享 Token，避免重复获取
- 使用 `provider: redis` 需自行声明 `org.springframework.boot:spring-boot-starter-data-redis`（`feign-auth` 对它的依赖是 `optional`，不会传递进来），再配置 Redis 连接（`spring.redis.*` 等；Boot 3 为 `spring.data.redis.*`）使容器中存在 `RedisConnectionFactory`；只用 `provider: local` 时无需任何 Redis 依赖，classpath 上也不会出现 Spring Data Redis
- 容器内**没有** `RedisConnectionFactory` 时（依赖被排除、`RedisAutoConfiguration` 被 exclude 等），启动即抛 `FeignAuthConfigurationException` 并在信息里点名 `feign-auth.cache.provider=redis` 与两种修法（补 Redis 配置或改回 `local`），不再是一句看不出根因的 `NoSuchBeanDefinitionException: TokenStore`
- 存储格式：键为纯 String（见 [5.7](#57-cache) 的 Key 格式表），值为**固定类型的 JSON**（只含 `accessToken` / `ttl` / `expireAt` 三个字段，不带任何类型元数据），由 `feign-auth` 自建的 `StringRedisTemplate`（键值均为 `StringRedisSerializer`）读写，令牌 JSON 经内部 `JsonUtils`（固定配置的 `ObjectMapper`）序列化与反序列化，**不借用**容器中已有的 `RedisTemplate` / `StringRedisTemplate` Bean 及其序列化器，因此使用方或其他组件的序列化配置不会破坏令牌读写
- 令牌条目不写 `@class` 之类的类型信息，读取时也**不以值里的类名决定实例化哪个类**：即使 Redis 被第三方写入（共享实例、弱口令、与其他业务共库等），恶意载荷也只会被拒绝并清理，不会被实例化；早期版本写入的带 `@class` 条目仍可正常读出，无需清缓存
- 默认 `lua` 模式下，读取到已过期条目或无法反序列化的值时，通过 Lua 比对刚读到的值的 SHA-1 摘要后再删除，避免误删并发写入的新令牌。`commands` 模式分步比对和删除。清理是惰性的，键的 Redis TTL 仍会兜底过期
- Redis 缓存值读取或解析失败时，Starter 的告警只记录缓存键、异常类型和处理方式。
- 模板层读取失败时拿不到原始值做比对，只记 WARN 并返回未命中，不删除该键（避免退化成无条件 `DEL`）
- 排障时可直接 `GET feign-auth:token:{serviceName}:{clientId}` 查看内容。注意该 JSON 内含**令牌明文**，Redis 实例需按敏感数据要求做访问控制与持久化策略
- 若使用方同时自备 `TokenStore` 与 `LockProvider`，Redis 连接是否存在都不受影响；只自备其一时，另一侧仍按上述规则快速失败。使用方自备 `TokenFetcher` 时本节的两条校验都不参与——此时 `feign-auth` 的缓存装配整体让位，容器里没有任何组件消费 `TokenStore` / `LockProvider`

### 9.3 锁机制

锁机制与缓存 provider 联动，确保同一 Token 不会被并发请求重复获取：

| Provider | 锁实现 | 说明 |
|---|---|---|
| `local` | 按 key 创建的公平锁（`ReentrantLock` + 引用计数回收） | 单实例内互斥，不同 key 之间无冲突 |
| `redis` | `SET NX` 获取租约，按 `redis.mode` 选择解锁实现 | 多实例协调取号 |

**本地锁特点：**

- 每个 key 一把公平锁：不存在两个 key 抢同一把锁的「假冲突」，慢的 token 端点不会拖住无关服务
- 锁对象按引用计数回收：持锁与排队中的线程都计入引用，计数归零才移除条目，不会在仍有线程排队时换用新锁；映射表大小只与同时在用的 key 数量有关
- 等待上限固定 10 秒，不可配置；超时抛 `Failed to acquire lock for key: <key>`，不再无限阻塞业务线程
- 本地锁**没有租期**，不会因超时被强行剥夺：回调卡死时该 key 的后续调用会等满 10 秒后失败，而不是让两个线程同时取号。持锁超过 10 秒时记一条 WARN（`FeignAuth [local-lock] callable exceeded lock hold limit for key: ...`），用于定位是哪个 key 卡住
- **启动期**也会检查等待预算与超时的关系：取号的最坏耗时（三个 HTTP 超时之和）超过固定 10 秒的等待上限时打一条 WARN——默认 5 + 5 + 10 = 20s 即会触发。慢取号期间同键的并发调用会等锁超时而失败；IdP 正常就慢的话请调小 `feign-auth.http.*` 超时。只告警不拦启动

**Redis 锁参数**（配置位于 `feign-auth.cache.redis`，仅影响内置 Redis 锁）：

- 锁租期 `lock-ttl-seconds`：默认 30 秒，从成功获取锁开始计时，不是令牌的缓存 TTL
- 重试间隔从 50 毫秒指数退避到 400 毫秒**基准**，并叠加 ±25% 抖动（实际 300~500 毫秒），避免大量实例同时重试。抖动叠在基准封顶**之后**：先叠抖动再截断的话，基准一封顶间隔就退化成固定的 400 毫秒，多实例反而会在同一时刻重试
- 等待总时长受 `lock-wait-timeout` 限制（默认 10 秒），与 `lock-max-retries` 谁先到达就按谁停止；仍未获取到锁则抛 `Failed to acquire lock for key: <key>`。同步 Redis 命令不能在执行中被业务线程取消；如果 `SET NX` 在截止时间后才返回，本次获取按超时处理，迟到成功取得的锁会先按 UUID 原子释放，业务回调不会执行
- 取锁阶段的 Redis 故障同样收敛为 `Failed to acquire lock for key: <key>`（`cause` 保留原始异常）：锁根本没拿到，不能报成「锁内执行失败」把排查方向带偏
- 默认 `lua` 模式下，解锁在 Lua 脚本内比对持有者标识后再 `DEL`。无脚本部署可选 [`commands` 模式](#redis-无-lua-模式)
- 仅在成功获取锁后执行解锁；解锁失败只记 WARN，锁会随 TTL 过期
- 取号回调耗时超过锁租期时记录 WARN：此时锁可能已被其他实例获得，存在重复取号风险；请保证 token endpoint 总耗时小于 `lock-ttl-seconds`。回调抛异常时同样会记（WARN 在 finally 中判定）
- **启动期**也会检查租期与超时的关系：取号的最坏耗时是三个 HTTP 超时之和（等连接池 + 建连 + 读响应，三段可以依次耗尽），租期短于它时打一条 WARN，点名 `lock-ttl-seconds` 与三个超时的实际值。只告警不拦启动——这属于「极端情况下可能重复取号」，配置本身仍能工作

### 9.4 取号的「双重检查」

`TokenFetcher.getCachedOrFetch` 的流程：

1. 锁外读一次缓存（大多数请求走这里，命中即返回）；
2. 未命中 → 获取锁 → 再读一次（避免并发重复取号）；
3. 仍未命中 → 取号 → 写缓存。

默认 `lua` 模式下，Redis 写回通过 Lua 原子校验锁 UUID。租约比对失败时回读已发布的 Token，缓存为空时本次取号失败。

这保证同一 `{服务名}:{clientId}` 在单实例内最多一个线程真正取号（Redis 模式下多实例也互斥）。

### 9.5 过期令牌的识别

远端响应满足以下任一条件时，`feign-auth` 认定缓存的令牌已过期：

1. **HTTP 状态码**命中 `expired-token-statuses`（默认 `[401, 421, 423]`）；
2. HTTP 状态码**不**命中，但服务是 OAuth2 且配置了 `response-status-field`，响应体该字段的值命中列表。

第 2 条用于「HTTP 码不规范、真实原因写在响应体里」的接口，例如：

```http
HTTP/1.1 400 Bad Request
Content-Type: application/json

{"code":401,"msg":"token expired"}
```

```yaml
auth:
  response-status-field: code
  expired-token-statuses: [401, 10001, -1]
```

规则：

- `response-status-field` 支持 `data.code` 这样的点分路径；只支持对象字段，不支持数组下标。
- 值必须是数字或数字字符串，才能与 `expired-token-statuses` 比较。
- 它只在**非 2xx** 响应上生效——`ErrorDecoder` 本来就不会处理 2xx。因此「返回 HTTP 200、却在响应体里报 token 过期」的接口无法通过它识别。
- Starter 的 `ErrorDecoder` 最多保留错误响应正文的前 **64 KiB**，按实际读取的字节计，不依赖 `Content-Length`。正文超限或读取失败时，已读前缀只用于异常诊断，不据此驱逐令牌；HTTP 状态码命中仍按原规则处理。
- `expired-token-statuses` 一旦配置就**完全替换**默认值，不会与 `[401, 421, 423]` 合并。留空（`[]`）时默认仍然生效。
- 因为该列表同时用于匹配 HTTP 码与业务码，配置了 `response-status-field` 时允许填写业务状态码（如 `10001`、`-1`）；未配置时启动校验要求取值落在 100–599 之间，以拦截 `4010` 这类笔误。
- 命中**业务状态码**时，异常本体的 `e.status()` 仍是 **HTTP 状态码**；业务状态码只出现在消息里（`returned 10001, ...`）。业务码不是 HTTP 码，写进 `e.status()` 会让使用方按状态码分支的逻辑走错分支，也与 `e.getCause().status()` 对不上。

此上限只约束 Starter 的错误解码器。如果底层客户端或 Feign 的 `HEADERS` / `FULL` 日志先缓冲整段正文，解码器无法限制这部分内存开销；生产环境建议使用 `BASIC` 或 `NONE` 日志级别。

### 9.6 驱逐、冷却与重放

判定过期后：

1. 调用 `invalidateToken` 删除缓存；删除时带上**本次请求实际发出的令牌**（取自最终请求的鉴权头，按 `token-prefix` 剥离后比较）——只有缓存里仍是它才会删除，迟到的 401 不会误删其他线程已刷新的新令牌；
2. 删除成功 → 抛 `RetryableException`，由 Feign 的 `Retryer` 决定是否重放；即使不重放，下次调用也会重新取号；
3. 冷却期外发现缓存里已是**别的**令牌（其他线程/实例已刷新）→ 不删除，同样抛 `RetryableException`，消息为 `OAuth2 token already refreshed elsewhere`，重放会直接用上新令牌；
4. 删除未命中（冷却期内或缓存已空）→ 抛不可重试的 `FeignAuthTokenException`，消息含 `token eviction skipped (cooldown or cache empty), request not retried`。

> 请求头缺失、有多个值、前缀不匹配或值为空白时，Feign 返回原响应对应的错误，保留缓存，也不重放。显式调用 `invalidateToken(serviceName, requestPath)` 仍可在冷却期外按键驱逐。自建 `TokenStore` 需要实现 `remove(key, expectedToken)` 才能按值比对。

同一 `{服务名}:{clientId}` 的驱逐有 **30 秒冷却**（**常量**，硬编码）：

- Redis 模式共享冷却状态。默认 `lua` 模式在一次操作中检查冷却、比对令牌、驱逐并设置冷却 TTL。进程内模式使用单调时钟计量冷却，自建存储可实现 `SharedEvictionTokenStore` 提供跨实例冷却。
- 本地及 Redis `lua` 模式的冷却从实际驱逐时起算。缓存已空或已被别人刷新时无需记录冷却。Redis `commands` 模式的冷却从成功写入共享标记时起算。
- 冷却期内的重复过期响应不再清缓存、不再重放，直接抛 `FeignAuthTokenException`。
- 目的：远端持续 401 时不形成「401 → 刷新 → 401」风暴轰击 IdP。
- 冷却期内的 WARN：`FeignAuth [oauth2] eviction suppressed by cooldown: service='...', clientId='...'`。

### 9.7 重试与请求重放

Starter 的默认 Feign `Retryer` 始终允许 `GET`、`HEAD`、`OPTIONS` 重放，并可通过 `feign-auth.retry.post-query-path-prefixes` 放行明确的 POST 查询路径。每次调用含首次最多 2 次尝试（初始退避参数 100ms，等待上限 1s）。它处理两类失败：

1. **Token 过期**：成功驱逐后，允许重放的方法可重新取号并携带新令牌重发。
2. **传输错误**：Feign 把连接中断、读取超时等 I/O 异常包装成 `RetryableException`，适用同样的方法限制和次数上限。

**POST 默认不重放。** 未命中白名单的 `POST` 以及 `PUT`、`PATCH`、`DELETE` 即使收到过期响应或遇到 I/O 异常，也直接把异常交给调用方，不会再次发送。过期令牌仍会驱逐；只添加 `Idempotency-Key` 请求头不会启用重放。

此限制由 Starter 的默认重试器 `SafeMethodRetryer` 保证。它**只对当前 Feign 客户端子上下文生效**：应用上下文（父上下文）里即使有别的 `Retryer` Bean，也**不会**顶掉它——否则一个与本 Starter 无关的全局重试器就会静默地让写请求被重放。要为某个客户端改用自己的重试策略，把 `Retryer` 声明在该客户端的 `@FeignClient(configuration = ...)` 里（见 [9.8](#98-关闭或自定义重放)）；此时 Starter 会在启动期打一条 WARN 点名该情况。

若底层 HTTP 客户端或外层框架另有重试策略，也要检查其写请求重放规则。若读方法实际存在业务副作用，请关闭自动重放。

每次重放都会重新执行 `RequestInterceptor` 和 `HeaderCustomizer`。若定制器必须消费一次性凭据，请关闭重放或确保同一业务请求幂等。

### 9.8 重放策略：默认、关闭与按客户端定制

#### 9.8.1 重试器的作用域是「Feign 客户端」，不是「第三方服务」

Starter 的重试器注册在 `FeignClientConfig` 里，而 `FeignClientConfig` 挂在 `@FeignClient(configuration = ...)` 上 → **每个 Feign 客户端一个 `Retryer`**。

一个 Feign 客户端可以按请求动态指向多个第三方服务（Feign 方法传入动态 `URI`，或前置拦截器改写目标），这些服务**共用**该客户端的 `Retryer`。

所以「不同服务用不同重试策略」的前提是**一个服务一个客户端**（或按策略分组）。若多个服务必须共用一个客户端，就得在自定义 `Retryer` 内部按目标地址分派，见 [9.8.5](#985-进阶按方法或按目标服务分派)。

#### 9.8.2 默认：SafeMethodRetryer

什么都不用配就是默认。每个挂了 `FeignClientConfig` 的客户端都会得到一个 `SafeMethodRetryer`：

| 维度 | 行为 |
|---|---|
| 始终允许重放的方法 | `GET`、`HEAD`、`OPTIONS` |
| 按配置允许重放的 POST | 最终请求路径命中 `feign-auth.retry.post-query-path-prefixes` |
| 允许重放的来源 | ① Token 过期驱逐成功后的重放；② 连接中断、读取超时等 I/O 异常 |
| 尝试次数 | 最多 2 次（首次 + 1 次重放），退避 100ms→上限 1s |
| 其他写请求（未命中白名单的 `POST`、`PUT`/`PATCH`/`DELETE`） | **不重放**，异常直接交给调用方（Token 仍会被驱逐） |

POST 查询接口可以这样配置：

```yaml
feign-auth:
  retry:
    post-query-path-prefixes:
      - /api/query
      - /api/search
```

路径按 `String.equals(prefix) || String.startsWith(prefix + "/")` 判断，因此前缀必须落在路径段边界上。配置只影响内置 `SafeMethodRetryer`，客户端子上下文中的自定义 `Retryer` 仍优先。

默认重试器的条件是 `@ConditionalOnMissingBean(value = Retryer.class, search = CURRENT)`——**只查该客户端自己的子上下文**。因此：

- 应用上下文（父上下文）里的 `Retryer` Bean **不会**顶掉 Starter 的安全默认，它仍治理你其它的 Feign 客户端；
- 只要在该客户端的子上下文中注册自己的 `Retryer` Bean，Starter 就自动让位，并打一条 WARN 说明「非幂等方法（POST/PUT/DELETE）将随该重试器被重放」。

启动期的告警形如：`FeignAuth: 当前生效的 Retryer 是 <类名>，已顶替内置的 SafeMethodRetryer；非幂等方法（POST/PUT/DELETE）将随该重试器被重放……`

#### 9.8.3 为某个客户端换一套策略

写一个普通的 `@Configuration` 类，在里面注册一个 `Retryer` Bean，然后把它放进该 `@FeignClient` 的 `configuration` 数组，**排在 `FeignClientConfig` 前面**：

```java
@FeignClient(name = "payment", url = "${feign-auth.services.payment.base-url}",
    configuration = {CustomRetryConfig.class, FeignClientConfig.class})
public interface PaymentClient { ... }
```

**数组顺序是硬要求。** `@ConditionalOnMissingBean` 在配置类被处理时求值：自定义配置类排在前，它的 `Retryer` Bean 定义先注册，`FeignClientConfig` 随后求值时就能看到它并让位。顺序写反不会「悄悄用错哪一个」，而是上下文里出现两个 `Retryer`、按类型查找直接失败——**启动即失败**，比静默降级好，但报错信息不直观。若顺序无法保证（例如配置类来自自动装配），给自定义 `Retryer` 加 `@Primary`。

#### 9.8.4 三个常用场景

**场景 A：完全关闭重放**（例如读方法实际有副作用）

```java
@Configuration
public class NoReplayConfig {

    @Bean
    public Retryer noReplayRetryer() {
        return Retryer.NEVER_RETRY;
    }

}
```

这会一并关掉 Token 过期后的那次重放：**驱逐仍会发生**（缓存被清、下次取号拿到新令牌），但当前请求直接把异常抛给业务方。

**场景 B：允许写请求重放**（仅限服务端明确保证幂等的接口）

```java
@Configuration
public class PermissiveRetryConfig {

    /**
     * 放宽写请求重放，但保留「最多 2 次尝试」的上限。
     * <p>例：{@code @FeignClient(configuration = {PermissiveRetryConfig.class, FeignClientConfig.class})}。
     * @return 允许写请求重放的重试器
     */
    @Bean
    public Retryer permissiveRetryer() {
        // 不要用 new Retryer.Default()：无参构造是 5 次尝试，会把写请求重放 5 次
        return new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2);
    }

}
```

`Retryer.Default` 不看请求方法，所有方法一视同仁。用它就等于**同时**放开了写请求的重放——所以只用在服务端保证幂等的客户端上；使用幂等键时，每次尝试必须复用同一个键。

**场景 C：只改次数与退避，并自定义只读方法限制**

内置的方法过滤不在 `Retryer.Default` 里，需要自己实现一份：

```java
@Configuration
public class ReadOnlyRetryConfig {

    @Bean
    public Retryer readOnlyRetryer() {
        return new ReadOnlyRetryer(new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 3));
    }

    /** 只允许 GET/HEAD/OPTIONS 重放，次数与退避交给 delegate。 */
    static final class ReadOnlyRetryer implements Retryer {

        private final Retryer delegate;

        ReadOnlyRetryer(Retryer delegate) {
            this.delegate = delegate;
        }

        @Override
        public void continueOrPropagate(RetryableException e) {
            Request request = e.request();
            Request.HttpMethod method = (request != null) ? request.httpMethod() : null;
            if (method != Request.HttpMethod.GET && method != Request.HttpMethod.HEAD
                    && method != Request.HttpMethod.OPTIONS) {
                throw e;
            }
            this.delegate.continueOrPropagate(e);
        }

        @Override
        public Retryer clone() {
            // 必须返回新实例：delegate 内部的尝试次数是实例字段，共享会导致并发请求互相偷走重试次数
            return new ReadOnlyRetryer(this.delegate.clone());
        }

    }

}
```

#### 9.8.5 进阶：按方法或按目标服务分派

Feign 的重试器拿得到请求本身——`RetryableException#request()` 里有 `httpMethod()` 和 `url()`。因此一个客户端内也能按目标第三方服务分派策略：

```java
@Configuration
public class PerServiceRetryConfig {

    @Bean
    public Retryer perServiceRetryer() {
        Map<String, Retryer> byAuthority = new HashMap<>();
        // api.service-a.com 的写请求服务端保证幂等，允许重放
        byAuthority.put("api.service-a.com:443", new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2));
        // 其余服务一律只重放读请求
        return new DispatchRetryer(byAuthority, new ReadOnlyRetryer(
                new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2)));
    }

    /** 按请求目标（scheme://host:port）挑选重试器；挑不到时用兜底的那个。 */
    static final class DispatchRetryer implements Retryer {

        private final Map<String, Retryer> byAuthority;
        private final Retryer fallback;

        DispatchRetryer(Map<String, Retryer> byAuthority, Retryer fallback) {
            this.byAuthority = byAuthority;
            this.fallback = fallback;
        }

        @Override
        public void continueOrPropagate(RetryableException e) {
            Retryer delegate = pick(e.request());
            delegate.continueOrPropagate(e);
        }

        @Override
        public Retryer clone() {
            Map<String, Retryer> fresh = new HashMap<>();
            this.byAuthority.forEach((key, value) -> fresh.put(key, value.clone()));
            return new DispatchRetryer(fresh, this.fallback.clone());
        }

        private Retryer pick(Request request) {
            if (request == null) {
                return this.fallback;
            }
            URI uri = URI.create(request.url());
            if (uri.getHost() == null) {
                return this.fallback;
            }
            int port = (uri.getPort() > 0) ? uri.getPort() : ("https".equals(uri.getScheme()) ? 443 : 80);
            String authority = uri.getScheme() + "://" + uri.getHost() + ":" + port;
            return this.byAuthority.getOrDefault(authority, this.fallback);
        }

    }

}
```

示例用到的 import：`feign.Request`、`feign.RetryableException`、`feign.Retryer`、`java.net.URI`、`java.util.HashMap`、`java.util.Map`、`java.util.concurrent.TimeUnit`。

分派器同样要正确实现 `clone()`：Feign 每次调用只 `clone()` 一次，因此 clone 必须给出**干净的尝试计数**，否则并发请求会互相消耗重试次数。

#### 9.8.6 四个必须注意的坑

| 坑 | 说明 |
|---|---|
| `new Retryer.Default()` 无参构造 | 是 **5 次尝试**且不限方法。想沿用 `feign-auth` 的 2 次上限就显式写 `new Retryer.Default(100, TimeUnit.SECONDS.toMillis(1), 2)` |
| `clone()` 返回 `this` | `Retryer.Default` 的尝试次数是**实例字段**，共享会让并发请求互相偷走重试次数——本该重试的请求可能一次都不重试 |
| 令牌过期重放不额外等待 | Starter 抛 `RetryableException` 时把 `retryAfter` 设为**当前时刻**，重放随即发生：取号是在重放时同步完成的（新令牌就在那次请求里取到），固定等 1 秒只是白等；「401→刷新→401」的循环由 30 秒驱逐冷却兜住。`retryAfter` 仍保持非 null（自定义 `Retryer` 用它区分令牌过期重放与传输失败，见速查表），`Retryer.Default` 遇到已到点的时刻不会睡 |
| 数组顺序写反 | 上下文里出现两个 `Retryer`，按类型查找失败 → 启动即失败。自定义配置类必须排在 `FeignClientConfig` 前面；顺序无法保证时给自定义 `Retryer` 加 `@Primary` |

#### 9.8.7 速查

| 需求 | 做法 |
|---|---|
| 默认且未配置 POST 白名单：只重放读请求 | 什么都不配 |
| 允许安全重放的 POST 查询 | 配置 `feign-auth.retry.post-query-path-prefixes` |
| 完全关闭重放 | `Retryer.NEVER_RETRY` |
| 放开写请求重放（服务端幂等） | `new Retryer.Default(100, 1000, 2)` |
| 只改次数/退避，保留只读限制 | 自定义 `Retryer` + 自行实现方法过滤（[9.8.4](#984-三个常用场景) 场景 C） |
| 一个客户端多个服务、各自策略 | 自定义 `Retryer` 按 `request.url()` 分派（[9.8.5](#985-进阶按方法或按目标服务分派)） |
| 只重放读请求、但令牌过期不重放 | 自定义 `Retryer` 判断 `e.retryAfter() != null`（传输错误的 `RetryableException` 该字段为 `null`，令牌过期重放非 `null`）后决定是否放行 |

---

## 10. 完整示例配置

一个同时包含多服务、多客户端凭证、多认证方式、多域名的完整配置：

```yaml
feign-auth:
  # —— 全局 ——
  fail-on-no-match: true
  cache:
    provider: local
  http:
    connect-timeout: 5s
    connection-request-timeout: 5s
    socket-timeout: 10s
    max-total: 200
    default-max-per-route: 50
  retry:
    post-query-path-prefixes:
      - /api/query
      - /api/search

  services:

    # OAuth2 — 多 Client，按路径匹配
    measure:
      base-url: https://api.service-a.com
      auth:
        type: oauth2
        token-url: https://api.service-a.com/oauth/token
        token-prefix: "Bearer "
        request-fields:
          client-id: clientId
          client-secret: clientSecret
          grant-type: grantType
        clients:
          - id: event-client
            secret: event-secret
            grant-type: client_credentials
            path-prefixes: [/api/measure/event, /api/measure/event2]
          - id: telemetry-client
            secret: telemetry-secret
            grant-type: client_credentials
            path-prefixes: [/api/measure/telemetry]
          - id: default-client             # 默认 Client（兜底）
            secret: default-secret
            grant-type: client_credentials

    # OAuth2 — GET 方式获取 Token，自定义字段名
    ast:
      base-url: https://api.service-b.com
      auth:
        type: oauth2
        token-url: https://api.service-b.com/oauth/token
        method: get                          # 凭据默认走 Authorization: Basic，不进查询串
        # client-authentication: parameters  # IdP 只读 query 参数时才需要（会 WARN 提示凭据在 URL 中）
        request-fields:
          client-id: appId
          client-secret: appSecret
        clients:
          - id: my-app-id
            secret: my-app-secret

    # OAuth2 — 自定义 Token 字段提取路径与显式过期时间
    psr:
      base-url: https://api.service-p.com
      auth:
        type: oauth2
        token-url: https://api.service-p.com/oauth/accessToken
        token-field: data.accessToken
        token-expires-in-seconds: 3600
        clients:
          - id: client-order
            secret: secret-order
          - id: client-default
            secret: secret-default
            path-prefixes: [/api/orders]

    # API Key — 同域名按路径匹配 + 兜底
    console-orders:
      base-url: https://api.service-d.com
      auth:
        type: api-key
        header-name: Authorization
        value: sk-orders-key
        path-prefixes: [/api/orders]

    console-default:
      base-url: https://api.service-d.com
      auth:
        type: api-key
        header-name: Authorization
        value: sk-default-key             # 兜底：命中 api.service-d.com 的其他所有路径
```

---

## 11. 场景配方

> 以下均使用 2.0.0 的 `feign-auth` 根键。示例省略了 `@FeignClient` 的 `name` 与方法，只保留关键部分。

### 11.1 IdP 协议适配

**老 IdP 只认查询参数**（IdP 不支持 Basic）：

```yaml
auth:
  type: oauth2
  token-url: http://legacy-idp.internal/oauth/token
  method: get
  client-authentication: parameters    # feign-auth 会记一条 WARN 提示凭据在 URL 中
  clients:
    - id: legacy-id
      secret: legacy-secret
```

**表单编码的 token 端点**（RFC 6749 惯例）：

```yaml
auth:
  type: oauth2
  token-url: https://api.example.com/oauth/token
  token-request-headers:
    Content-Type: application/x-www-form-urlencoded
  clients:
    - id: my-client
      secret: my-secret
```

**令牌在嵌套字段 + 显式 TTL**（响应形如 `{"code":0,"data":{"accessToken":"...","expires":7200}}`）：

```yaml
auth:
  type: oauth2
  token-url: https://api.example.com/auth/token
  token-field: data.accessToken
  token-expires-in-seconds: 7200    # 不依赖响应里的 expires
  expire-ahead-seconds: 300         # 提前 5 分钟刷新
  clients:
    - id: psr-client
      secret: psr-secret
```

**自定义取号字段名**（`appId` / `appSecret`）：

```yaml
auth:
  type: oauth2
  token-url: https://api.example.com/oauth/token
  request-fields:
    client-id: appId
    client-secret: appSecret
    grant-type: grantType
  clients:
    - id: my-app-id
      secret: my-app-secret
      grant-type: client_credentials
```

请求体变为 `{"appId":"...","appSecret":"...","grantType":"client_credentials"}`。若省略 `request-fields.grant-type` 或 `clients[].grant-type`，则**不发送**该参数（见 [6.4](#64-取号参数与-grant-type)）。

**用业务状态码识别过期令牌**：

```yaml
auth:
  type: oauth2
  token-url: https://api.example.com/oauth/token
  response-status-field: code
  expired-token-statuses: [401, 10001, -1]
  clients: [{ id: c, secret: s }]
```

响应 `400 {"code":10001,"msg":"token expired"}` → 驱逐，是否重放由 `Retryer` 决定。

**自定义过期状态码**（某些网关用 `419` 或 `403` 表示令牌失效）：

```yaml
auth:
  expired-token-statuses: [401, 403]
```

一旦配置了列表，默认的 `[401, 421, 423]` 不再生效，需自行补全；未配置 `response-status-field` 时列表元素必须在 100–599 之间。

### 11.2 路由

**同 host 多个 API Key + 兜底**：

```yaml
feign-auth:
  services:
    console-orders:
      base-url: https://api.console.com
      auth:
        type: api-key
        value: sk-orders
        path-prefixes: [/api/orders]

    console-default:
      base-url: https://api.console.com
      auth:
        type: api-key
        value: sk-default        # 没有 path-prefixes → 兜底
```

**同一个 host 混合认证方式**（`/public/**` 用 API Key，其余用 OAuth2）：

```yaml
feign-auth:
  services:
    partner-public:
      base-url: https://api.partner.com
      auth:
        type: api-key
        value: sk-public
        path-prefixes: [/public]

    partner-api:
      base-url: https://api.partner.com
      auth:
        type: oauth2
        token-url: https://api.partner.com/oauth/token
        clients:
          - id: partner-client
            secret: partner-secret
```

两种认证类型的服务是**同一组候选**，一起按「最长前缀 → 兜底」竞争。上面 OAuth2 服务靠「无前缀的默认凭证」成为兜底项，API Key 服务靠 `/public` 前缀参与竞争，两者不冲突。但如果 API Key 服务也没有 `path-prefixes`，同一作用域就会出现两个兜底，抛 `Multiple fallback services configured for baseUrl=...`。同一 host 的不同基础目录可以分别配置兜底。

**同一服务不同接口用不同 Header 名**：`token-header` 是服务级配置，同一服务下所有请求共用。若确实需要同一 token 写入不同 Header：

- 用 `HeaderCustomizer` 在业务请求上补一个副本头（例如同时写 `x-token` 与 `X-Auth-Token`）；
- 或拆成两个服务配置：同一 base-url、**各自带路径前缀的 Client 且都不设默认 Client**，两组前缀互不重叠。注意不要给同一作用域的两边都配默认 Client。

### 11.3 部署形态

**Redis 多实例共享令牌**：

```yaml
feign-auth:
  cache:
    provider: redis
    redis:
      key-prefix: "myapp:auth:"
  services: ...
```

```yaml
spring:
  redis:
    host: redis.internal
    port: 6379
    password: ${REDIS_PASSWORD}
```

并确保 POM 中显式声明了 `spring-boot-starter-data-redis`。多实例下同一个 `{服务名}:{clientId}` 只会有一个实例真正取号（Redis 锁），其余实例读到同一份令牌。

**本地开发使用 HTTP 回环地址**：

```yaml
auth:
  token-url: http://localhost:8080/oauth/token
```

本地开发用明文 `http://` 回环地址不会被拦阻，也不会因此告警；仍建议生产使用 HTTPS。

**迁移期允许未匹配请求放行**：

```yaml
feign-auth:
  fail-on-no-match: false
```

仅建议在灰度/迁移期使用：未匹配的请求会**不带任何鉴权头**发出，每个未匹配请求都会记一条 WARN。

### 11.4 定制

#### 11.4.1 自定义锁与 Token 缓存

业务系统可以分别注册 `LockProvider` 和 `TokenStore` Bean。Starter 按接口类型让位，`TokenFetcher` 会使用容器中的实现。只提供其中一个 Bean 时，另一个仍按 `feign-auth.cache.provider` 装配。若要保留内置 Redis Token 缓存并替换锁，设置 `feign-auth.cache.provider: redis` 并提供 Spring Data Redis 的 `RedisConnectionFactory`。两者均由业务系统提供时，Starter 无需 `RedisConnectionFactory`。

下面的两个配置类均放在业务应用中，并通过组件扫描或 `@Import` 注册。Redisson 依赖由业务应用引入，`RedissonClient` Bean 也由业务应用提供。同一应用的各实例使用相同的锁名前缀和缓存名称，按应用与环境划分命名空间。从内置 Redis 锁迁移时，应统一切换所有共享该 Token 缓存的实例，混合部署会使用两套锁键。

**用 Redisson `RLock` 实现 `LockProvider`**

```java
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class RedissonAuthLockConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(RedissonAuthLockConfiguration.class);

    @Bean
    public LockProvider feignAuthLockProvider(RedissonClient redisson) {
        return new LockProvider() {
            @Override
            public <T> T execute(String key, Callable<T> action) {
                RLock lock = redisson.getLock("orders:prod:feign-auth:redisson-lock:" + key);
                boolean acquired = false;
                try {
                    acquired = lock.tryLock(10, TimeUnit.SECONDS);
                    if (!acquired) {
                        throw new FeignAuthTokenException("Failed to acquire lock for key: " + key);
                    }
                    return action.call();
                }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new FeignAuthTokenException("Token refresh interrupted for key: " + key, ex);
                }
                catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
                    throw ex;
                }
                catch (Exception ex) {
                    throw new FeignAuthTokenException("Token refresh failed for key: " + key, ex);
                }
                finally {
                    if (acquired) {
                        try {
                            lock.unlock();
                        }
                        catch (RuntimeException ex) {
                            LOG.warn("FeignAuth lock release failed for key '{}' ({})",
                                    key, ex.getClass().getSimpleName());
                        }
                    }
                }
            }
        };
    }
}
```

示例用 `tryLock(waitTime, unit)` 配置取锁等待时间，由 Redisson watchdog 续期。执行回调和释放锁发生在同一线程。这段实现继承 `executeWithOwner` 的默认行为，`TokenFetcher` 会调用 `TokenStore.put`，因此与内置 Redis 缓存搭配时，写回缺少内置 Redis 锁 UUID 的原子校验。若业务要求拒绝旧持有者写回，由配套的锁实现通过 `executeWithOwner` 传递所有权或版本标识，存储实现通过 `putIfOwner` 在共享后端原子校验并写入。 [Redisson 锁文档](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)

**用业务已有的 Redisson `RMapCache` 实现 `TokenStore`**

需要自行管理共享缓存时，可注册下面的 Bean。它按条目设置 TTL，清理过期或非法值时按读到的 JSON 比对后删除，401 驱逐也会比对请求实际使用过的 Token。业务系统使用其他共享存储时可以实现同一接口。

```java
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import io.github.devoracode.feignauth.support.JsonUtils;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class RedissonAuthStoreConfiguration {

    @Bean
    public TokenStore feignAuthTokenStore(RedissonClient redisson) {
        RMapCache<String, String> cache = redisson.getMapCache(
                "orders:prod:feign-auth:tokens", StringCodec.INSTANCE);
        return new TokenStore() {
            @Override
            public OAuth2AccessToken get(String key) {
                String value = cache.get(key);
                OAuth2AccessToken token = readToken(value);
                if (token != null && !token.isExpired()) {
                    return token;
                }
                if (value != null) {
                    cache.remove(key, value);
                }
                return null;
            }

            @Override
            public void put(String key, OAuth2AccessToken token) {
                cache.fastPut(key, JsonUtils.toJson(token), Math.max(1L, token.getTtl()), TimeUnit.SECONDS);
            }

            @Override
            public boolean remove(String key) {
                return cache.fastRemove(key) > 0;
            }

            @Override
            public boolean remove(String key, String expectedAccessToken) {
                if (expectedAccessToken == null) {
                    return remove(key);
                }
                String value = cache.get(key);
                OAuth2AccessToken token = readToken(value);
                return token != null && expectedAccessToken.equals(token.getAccessToken())
                        && cache.remove(key, value);
            }

            private OAuth2AccessToken readToken(String value) {
                try {
                    return JsonUtils.fromJson(value, OAuth2AccessToken.class);
                }
                catch (IllegalArgumentException ex) {
                    return null;
                }
            }
        };
    }
}
```

这个 `TokenStore` 示例的驱逐冷却由 `TokenFetcher` 在各实例内维护。需要跨实例共享驱逐冷却时，提供实现了 `SharedEvictionTokenStore` 的存储，在共享后端协调按值删除和冷却。

示例中的 `RLock` 和 `RMapCache` 内部会执行 Lua，适用于允许脚本的 Redis。`feign-auth.cache.redis.mode` 只选择 Starter 内置实现，业务 Bean 按自身的 Redis 客户端配置运行。

**完全接管取号**：

```java
@Bean
public TokenFetcher tokenFetcher(FeignAuthProperties properties,
                                 OAuth2ClientMatcher clientMatcher,
                                 TokenStore tokenStore,
                                 LockProvider lockProvider) {
    return new MyTokenFetcher(properties, clientMatcher, new MyTokenClient(), tokenStore, lockProvider);
}
```

**自定义重试次数**：配置客户端专属的 `Retryer` 时，应同时限制允许重发的方法，见 [9.8](#98-关闭或自定义重放)。

---

## 12. 扩展点

所有默认 Bean 都带 `@ConditionalOnMissingBean`，可以用同类型 Bean 替换。

| 扩展点 | 类型 | 替换后 |
|---|---|---|
| `HeaderCustomizer` | 接口 | 追加到内置管线，不替换（多个定制器按 `@Order` 依次执行） |
| `TokenStore` | 接口 | 本地/Redis 实现让位 |
| `LockProvider` | 接口 | 本地/Redis 实现让位 |
| `TokenFetcher` | 类 | 整个取号装配让位：不再注册内置取号客户端，也不触发 Redis 连接校验 |
| `OAuth2TokenRequestClient` | 类 | 内置 Apache HttpClient 让位 |
| `ServiceMatcher` / `OAuth2ClientMatcher` / `HeaderManager` | 类 | 可替换，用于自定义匹配策略或完全接管 Header 管线 |

**自定义鉴权路由**：内置 `ServiceMatcher` 将服务内路径传给 `TokenFetcher` 和 `OAuth2ClientMatcher`。自定义 `ServiceMatcher` 可在构造 `ResolvedService` 时传入第三个参数指定该路径；沿用两参数构造方法时仍使用完整请求路径。

`TokenStore` 与 `LockProvider` 可以分别替换。装配规则、Redisson 示例及自定义实现如何保留原子写回和共享驱逐冷却，见 [11.4.1](#1141-自定义锁与-token-缓存)。

**替换取号 HTTP 客户端**（该类不是接口，需要继承并覆写 `requestToken`）：

```java
@Bean
public OAuth2TokenRequestClient myClient(HeaderManager headerManager, FeignAuthProperties properties) {
    return new OAuth2TokenRequestClient(
        new OAuth2TokenResponseParser(), headerManager, properties.getHttp()) {
        @Override
        public OAuth2AccessToken requestToken(String serviceName,
                                              FeignAuthProperties.Service service,
                                              FeignAuthProperties.Client client) {
            // 走你自己的 HTTP 实现
            return super.requestToken(serviceName, service, client);
        }
    };
}
```

若你的实现持有资源，实现 `AutoCloseable` 以便容器关闭时释放。

---

## 13. 排障

### 13.1 分诊流程

**第 1 步：打开 DEBUG 日志**

```yaml
logging:
  level:
    io.github.devoracode.feignauth: DEBUG
```

**第 2 步：按现象二分**

| 现象 | 方向 |
|---|---|
| 一条 `FeignAuth` 日志都没有，对端直接 401 | 没挂 `configuration = FeignClientConfig.class` → 见 [4.2](#42-声明-feignclient) |
| 抛 `no service config matched` | target 与 `base-url` 对不齐 → 见 [13.2](#132-报错索引) |
| 有 `fetching new token` 但对端仍 401 | 令牌取到了但 Header 写法不对 → 检查 `token-header` / `token-prefix` |
| 日志里反复 `fetching new token` + `eviction suppressed by cooldown` | 下游仍报告令牌过期，冷却期内跳过缓存驱逐 → 检查下游为何拒绝令牌 |
| 启动期就失败 | 配置校验类错误 → 看异常里的配置键名 |

**第 3 步：核对 target**

确认 `@FeignClient(url = ...)` 展开后的实际 URL 是否为预期的协议、域名、端口。

**第 4 步：取号问题看异常 cause**

`FeignAuthTokenException` 的 cause 链里有 IdP 的状态码与正文片段；异常本体也带上了状态码（`e.status()`）与请求信息。

**第 5 步：Redis 模式直接查键**

```bash
GET feign-auth:token:<服务名>:<clientId>
```

### 13.2 报错索引

Feign 调用在取号阶段失败时，已经归类的 `FeignAuthConfigurationException` 和 `FeignAuthTokenException` 原样抛出。前者应修正配置；后者可根据具体原因决定是否降级。未归类的底层异常只包装一次，`cause` 直接指向原异常。

**`FeignAuthTokenException` 是 `feign.FeignException` 的子类**，因此使用方既有的 `catch (FeignException e)`、`@ExceptionHandler(FeignException.class)` 与按 `e.status()` 分支的逻辑都能直接接住：

| 场景 | `e.status()` | `e.request()` | `e.contentUTF8()` |
|---|---|---|---|
| 远端返回 4xx/5xx | 远端的真实状态码 | 有 | 有（最多 64 KiB 的正文前缀） |
| 令牌端点返回非 2xx | 令牌端点的状态码 | 无 | 无 |
| 锁超时、缓存故障、序列化失败等本地失败 | `-1`（无 HTTP 响应） | 无 | 无 |

`e.status()` 一律是 **HTTP 状态码**。用 `response-status-field` 判定令牌过期时命中的是业务状态码（如 `10001`），它只出现在异常消息里，不进 `e.status()`。

`cause` 链里仍然是 Feign 按状态码构造的原始 `FeignException`（`BadRequest` / `NotFound` 等子类），既有读 `getCause()` 的代码不受影响。

| 消息 | 原因 | 处理 |
|---|---|---|
| `FeignAuth: no service config matched for baseUrl=..., path=...` | 有效请求地址或路径不在任何服务范围内；或范围内无前缀/兜底命中 | 核对协议、主机、端口、基础路径和前缀/兜底配置 |
| 消息后半段 `configured services: [name -> url]` | 同上 | 用清单快速对比拼写、端口、协议 |
| `... have invalid auth config: <name> (unsupported auth.type '...')` | `auth.type` 拼错或未配置 | 改为 `oauth2` / `api-key` |
| `... (auth config is missing, expected auth.type 'oauth2' or 'api-key')` | 服务下缺 `auth` | 补 `auth` 块 |
| `FeignAuth: service '<name>' has no auth config` | 同上（拦截器侧防御） | 同上 |
| `FeignAuth: service '<name>' returned <状态码>, <说明>` | 远端返回 4xx/5xx，**且不是**被判定为令牌过期 | 按状态码定位：401 凭证无权、403 被拒、404 路径不存在、429 限流、5xx 远端不可用。异常本身是 `FeignException` 的子类，`e.status()` / `e.request()` / `e.contentUTF8()` 可直接用（正文最多 64 KiB）；cause 仍是 Feign 按状态码构造的 `FeignException` |
| `FeignAuth [oauth2] failed to obtain token for service='...', path=...` | 取号失败日志；也是拦截器包装未归类异常时的消息 | 先看异常类型与消息，有 `cause` 时查看原始异常 |
| `token-url is required for OAuth2 service baseUrl=...` | 没配 `token-url` | 补配置 |
| `OAuth2 client id and secret are required for service baseUrl=...` | `clients[].id` / `secret` 有空值 | 补全凭证 |
| `No OAuth2 clients configured for service: <name>` | 没配 `clients` | 至少配一个 |
| `No OAuth2 client matched requestPath=... for service=...` | 所有 Client 都带前缀且都没命中 | 加默认 Client 或补前缀 |
| `Multiple OAuth2 clients matched requestPath=...` | 两个 Client 前缀长度相同且都命中 | 消除歧义 |
| `Multiple default OAuth2 clients configured for service: <name>` | 两个 Client 都没配前缀 | 只留一个默认 Client |
| `Multiple services matched requestPath=... for baseUrl=...` | 同 host 下两个服务前缀等长命中 | 调整前缀 |
| `Multiple fallback services configured for baseUrl=...` | 最具体的作用域内有多个兜底服务 | 同一作用域只留一个 |
| `API key value is required for service: <name>` | `type: api-key` 但 `value` 为空 | 补 `value` |
| `FeignAuth: invalid configuration feign-auth.cache.provider=..., must be either 'local' or 'redis'` | provider 拼错/空 | 改为合法值 |
| `FeignAuth: invalid configuration feign-auth.http.*` | 超时/池大小越界 | 见 [5.8](#58-http) |
| `FeignAuth: invalid configuration feign-auth.retry.post-query-path-prefixes=...` | POST 查询白名单含 null、空白或缺少实际路径段的项 | 修正路径前缀，或用显式 `/` 放行全部 POST |
| `FeignAuth: invalid configuration feign-auth.services.*.auth.expired-token-statuses=...` | 未配 `response-status-field` 时值不在 100–599 | 改正状态码，或改用 `response-status-field` + 业务码 |
| `FeignAuth: feign-auth.cache.provider=redis but no RedisConnectionFactory...` | 未引入 data-redis 或排除了 RedisAutoConfiguration | 补依赖并配置 `spring.redis.*`（Boot 3 为 `spring.data.redis.*`），或改 `local` |
| `Token request failed: 401, error=invalid_client` | IdP 拒绝凭证 | 核对 id/secret、grant-type、认证方式 |
| `Token request failed: 400, error=invalid_request` | 请求形态不对 | 确认 Content-Type 与请求体编码一致 |
| `Token request failed: <异常类型>` | 取号请求或读取响应失败 | 核对 URL、网络和超时配置 |
| `Invalid token-url for service '...'` | `token-url` 无法解析为合法 URI | 核对服务的 `token-url` |
| `Token field '...' not found or blank in response` | `token-field` 路径未命中或字段值无效 | 确认路径指向非空白字符串或数字 |
| `Token field not found in response` | `access_token`、`accessToken`、`token` 均缺失或无效 | 确认至少一个默认字段包含非空白字符串或数字，或配置正确的 `token-field` |
| `Token response exceeds 65536 bytes...` | 2xx 响应体超过 64 KiB | 检查 IdP 是否返回异常内容 |
| `Serialize token request failed` | 取号请求体序列化失败 | 检查取号参数与字段值 |
| `Invalid Content-Type in token-request-headers: '...'` | Content-Type 无法解析 | 修正值 |
| `Unsupported OAuth2 token request Content-Type: '...'` | 不是 JSON 族或表单 | 只支持这两类 |
| `Unsupported OAuth2 token method: ...` | `method` 不是 get/post | 修正 |
| `Failed to acquire lock for key: ...` | 锁等待超过 `lock-wait-timeout`（本地锁固定 10 秒）、达到 `lock-max-retries`，或取锁阶段的 Redis 故障（看 cause） | 检查是否有长事务占锁/Redis 故障，必要时调大 Redis 锁等待上限 |
| `FeignAuth: token eviction failed for service='...'` | Redis 驱逐异常 | 看 cause |
| `Service config not found: <name>` | 内部服务名与配置对不上 | 检查服务名拼写 |
| `FeignAuth: invalid configuration feign-auth.services.<name>.base-url=<值>, must not be blank` | 该服务没配 `base-url`，永远匹配不到任何请求 | 补 `base-url` |
| `FeignAuth: invalid configuration feign-auth.services.<name>.base-url=<值>, must be an absolute URL with scheme and host ...` | `base-url` 漏写了 scheme（如 `api.example.com`） | 改成 `https://host[:port][/path]` |
| `FeignAuth: invalid configuration feign-auth.services.<name>.base-url=<值>, must use http or https` | `base-url` 不是 http(s) 协议 | 改成 `https://...` |

### 13.3 日志与可观测性

| Logger | 级别 | 场景 |
|---|---|---|
| `...feign.FeignAuthRequestInterceptor` | DEBUG | 每个请求注入了哪个 Header（不含令牌值） |
| `...feign.FeignAuthRequestInterceptor` | ERROR | 取号失败 |
| `...feign.FeignAuthRequestInterceptor` | WARN | `fail-on-no-match=false` 时未匹配服务（每个请求一条） |
| `...feign.FeignAuthStatusHandler` | WARN | 令牌过期驱逐/冷却、读取响应体失败、URL 解析失败（每个响应一条） |
| `...oauth2.TokenFetcher` | INFO | `fetching new token`、`token evicted` |
| `...oauth2.TokenFetcher` | WARN | 冷却期内驱逐被抑制 |
| `...oauth2.OAuth2TokenRequestClient` | WARN / DEBUG | `Failed to close token response: ...`、凭证进查询串（每次取号）、Authorization 已配置所以不代发（DEBUG） |
| `...oauth2.lock.RedisLockProvider` | WARN | 解锁失败，锁会随 TTL 过期 |
| `...oauth2.store.RedisTokenStore` | WARN | 反序列化失败，已删除坏键 |

Starter 的取号失败日志不会回显端点 URL 或响应正文；这不涵盖 Apache HttpClient 的报文调试日志，生产环境应保持关闭。Redis 中仍存有令牌明文，访问控制需自行保证。

---

## 14. 生产就绪检查清单

- [ ] `token-url` 使用 HTTPS；生产环境不放宽证书校验。
- [ ] 客户端密钥不写在代码库中，用环境变量/配置中心注入（`${ORDER_SECRET}`）。
- [ ] `fail-on-no-match` 保持默认 `true`；确需放行时记录到期时间与原因。
- [ ] 若为写请求启用了自定义重放，服务端已提供幂等保障，且每次尝试复用相同幂等键。
- [ ] `HeaderCustomizer` 无副作用（重试会重复执行）。
- [ ] 多实例部署使用 `cache.provider: redis`，并确认 Redis 访问控制（令牌为明文）。
- [ ] `cache.redis.key-prefix` 按应用隔离，避免与其他系统共用键空间。
- [ ] 已配置 `expired-token-statuses` 与（必要时）`response-status-field`，并覆盖真实网关行为。
- [ ] 生产日志级别不会把 URL/查询串打全（GET + `parameters` 时密钥在 query 中）。
- [ ] 已核对 `@FeignClient(url)` 与 `base-url` 的协议、端口、路径前缀。
- [ ] 对 `TokenFetcher` 的 INFO 日志配置告警：短时间内大量 `fetching new token` 通常意味着 IdP 拒绝或 TTL 配置异常。
- [ ] 为 Redis 模式准备降级方案（Redis 不可用时取号与驱逐会失败）。

---

## 15. 升级到 2.0.0

2.0.0 有四项破坏性变更，升级时逐项检查。

### 15.1 配置根键 `feign` → `feign-auth`

```yaml
# 1.x
feign:
  services: ...

# 2.0.0
feign-auth:
  services: ...
```

旧键**静默失效**：应用能正常启动，`services` 为空，每个请求运行期抛 `FeignAuthConfigurationException`。必须整片改名，不能只改一部分。

### 15.2 取消全局 `auth` 层

| 1.x | 2.0.0 |
|---|---|
| `feign.auth.cache.*` | `feign-auth.cache.*` |
| `feign.auth.http.*` | `feign-auth.http.*` |
| `feign.auth.fail-on-no-match` | `feign-auth.fail-on-no-match` |

各服务下的 `feign.services.<name>.auth.*` 层级不变，只是根键改为 `feign-auth.services.<name>.auth.*`。

### 15.3 `@FeignClient` 占位符同步改名

```java
// 1.x
url = "${feign.services.order.base-url}"
// 2.0.0
url = "${feign-auth.services.order.base-url}"
```

这类写法**不会编译报错**，漏改会让 Feign 拿到解析不出的字面量。

### 15.4 环境变量名不变

`SystemEnvironmentPropertyMapper` 映射时会丢掉短横线、把 `.` 换成 `_`，因此：

```text
feign-auth.cache.provider     → FEIGNAUTH_CACHE_PROVIDER
feign.services.x.base-url     → FEIGN_SERVICES_X_BASEURL  （旧）
feign-auth.services.x.base-url → FEIGNAUTH_SERVICES_X_BASEURL（新）
```

注意：`FEIGN_AUTH_...`（带下划线分段）在改名前后都不会生效，不必为其调整。

### 15.5 自定义 `@Bean FeignAuthProperties` 的代码

`FeignAuthProperties.GlobalAuth`、`getAuth()`、`setAuth()` 已删除，改为：

- `getCache()` / `setCache(...)`
- `getHttp()` / `setHttp(...)`
- `isFailOnNoMatch()` / `setFailOnNoMatch(...)`
- `getServices()`

显式 `setCache(null)` / `setHttp(null)` 会回退默认对象，不会 NPE。

### 15.6 `cache.provider: redis` 的项目补依赖

`spring-boot-starter-data-redis` 不再传递引入，需在自身 POM 显式声明。漏声明时启动失败并点名 `feign-auth.cache.provider=redis` 与两种修法。

### 15.7 其它可观察变化

- 「凭据进查询串」告警不再去重：每次取号各记一条 WARN（此前按服务只记一次），文案与 logger 名均与 1.19.0 相同。「非 https `token-url`」告警自 2.0.0 起移除，明文端点不再有任何日志提示。
- 移除热路径 WARN 去重：`fail-on-no-match: false` 时「未匹配到服务」与「请求 URL 无法解析」两类 WARN 改回每个请求一条，不再压成 `DEBUG`。
- `PathUtils` 新增公共 API `parseBaseUrl` / `BaseUrlParts`；既有方法签名与语义不变。

---

## 16. 已知限制

1. **`response-status-field` 只在非 2xx 响应上生效**：HTTP 200 但响应体里报 token 过期的接口无法自动识别。
2. **`response-status-field` 只支持对象路径**，不支持数组下标；值必须能转成整数（数字或数字字符串）。
3. **取号 HTTP 客户端不自动重试、不跟随 3xx**：连接失败/超时直接抛 `FeignAuthTokenException`；重试交给 Feign `Retryer`。
4. **`token-url` 缺少协议名或使用非 HTTP 协议**时请求期失败，错误文案不总带配置键（见 [6.6](#66-凭据与传输安全)）。
5. **改写请求地址必须发生在鉴权拦截之前**：使用动态 `URI` 参数，或确保改写目标的拦截器先执行。支持排序的 Spring Cloud OpenFeign 版本可将改写用的 Bean 拦截器排在本 Starter 的 `Ordered.LOWEST_PRECEDENCE` 之前；不支持排序时优先使用动态 `URI`。
   `HeaderCustomizer` 改写目标会被拒绝。鉴权之后执行的其他拦截器或底层 `Client` 的目标改写、重定向不在此检查范围内，请勿在这些阶段跨目标转发鉴权头。
6. **`path-prefixes` 中的 `//` 不会被折叠**，而请求路径会被折叠；前缀里不要写连续斜杠。
7. **同一归一化作用域只能有一个兜底**（API Key 无前缀 / OAuth2 有默认凭证）。不同基础目录可以分别设置；有重叠时取最具体的目录。
8. **`expired-token-statuses` 一旦配置就完全替换默认值**，不会与 `[401, 421, 423]` 合并。
9. **本地缓存是懒清理**：过期条目在被访问时才删除；不访问就不会释放（无后台线程）。
10. **Redis 缓存存令牌明文**，需按敏感数据管理。
11. **服务发现（负载均衡名）通常无法匹配**：匹配依赖 target 的真实 scheme/host/port，请显式给 `url` 或接受 `fail-on-no-match` 的放行语义。
12. **`token-field` 只支持对象键路径**，不支持数组下标。
13. **`@FeignClient` 的 `name` 与配置中的服务名无绑定**：服务名只用于配置引用、缓存键、日志与定制器。
14. **2.0.0 的兼容范围**：Spring Boot 2.2.x ~ 3.5.x（Boot 3 需 JDK 17）；CI 矩阵逐个小版本验证（JDK 8 下 Boot 2.2–2.7，JDK 17 下 Boot 3.0–3.5）。

---

## 附录 A：常量与默认值速查

**配置默认值**

| 键 | 默认值 |
|---|---|
| `feign-auth.fail-on-no-match` | `true` |
| `feign-auth.cache.provider` | `local` |
| `feign-auth.cache.redis.mode` | `lua` |
| `feign-auth.cache.redis.key-prefix` | `feign-auth:` |
| `feign-auth.cache.redis.lock-wait-timeout` | `10s` |
| `feign-auth.cache.redis.lock-max-retries` | `60` |
| `feign-auth.cache.redis.lock-ttl-seconds` | `30` |
| `feign-auth.http.connect-timeout` | `5s` |
| `feign-auth.http.connection-request-timeout` | `5s` |
| `feign-auth.http.socket-timeout` | `10s` |
| `feign-auth.http.max-total` | `200` |
| `feign-auth.http.default-max-per-route` | `50` |
| `feign-auth.retry.post-query-path-prefixes` | 空列表 |
| `auth.type` | 无默认，**必须写** |
| `auth.method` | `post` |
| `auth.client-authentication` | `auto` |
| `auth.token-header` | `x-token` |
| `auth.header-name` | `Authorization` |
| `auth.token-prefix` | 空 |
| `auth.expire-ahead-seconds` | `60` |
| `auth.expired-token-statuses` | `[401, 421, 423]` |
| `auth.request-fields.client-id` | `client_id` |
| `auth.request-fields.client-secret` | `client_secret` |
| `auth.request-fields.grant-type` | `grant_type` |
| `clients[].grant-type` | `client_credentials` |

**代码常量**（改动需同步本文）

| 常量 | 值 | 位置 |
|---|---|---|
| 令牌 TTL 兜底 | `7200` 秒 | `OAuth2TokenResponseParser` |
| 令牌 TTL 上限 | `86400` 秒（1 天） | `OAuth2TokenResponseParser` |
| 令牌 TTL 下限 | 令牌存活期的 `1/10`（至少 1 秒） | `OAuth2TokenResponseParser` |
| 取号响应体上限 | `65536` 字节（64 KiB） | `TokenResponseBodyReader` |
| Feign 错误响应正文保留上限 | `65536` 字节（64 KiB） | `FeignAuthStatusHandler` |
| 令牌驱逐冷却 | `30` 秒 | `TokenFetcher` |
| `expires_in` 搜索深度 | `3` 层 | `OAuth2TokenResponseParser` |
| 本地锁条目回收 | 引用计数归零即移除 | `LocalLockProvider` |
| 本地锁持锁告警阈值 | `10s`（与等待上限同值） | `LocalLockProvider` |
| 本地锁等待上限 / Redis 锁默认等待上限 | `10s` / `10s` | `LocalLockProvider` / `FeignAuthProperties.Redis` |
| Redis 锁 TTL / 退避 | `30` 秒 / `50ms` → `400ms` 基准（±25% 抖动，实际 300~500ms） | `RedisLockProvider` |
| 默认 Retryer | `GET`、`HEAD`、`OPTIONS`，以及命中白名单的 POST；最多 `2` 次尝试，初始退避参数 `100ms`，等待上限 `1s` | `SafeMethodRetryer` |
| URL 派生值缓存上限 | `256` 条 | `ServiceMatcher` |
| Token 字段查找顺序 | `access_token` → `accessToken` → `token` | `OAuth2TokenResponseParser` |
| 过期时间字段查找顺序 | `expires_in` → `expiresIn` → `expire_in` → `expireIn` | `OAuth2TokenResponseParser` |
| 端口归一化 | `http` → `80`，`https` → `443` | `PathUtils` |

---

## 附录 B：术语表

按本文用法解释，不是通用定义的完整版本。

| 术语 | 在本文里的意思 | 主要出现在 |
|---|---|---|
| starter | Spring Boot 的「自动装配依赖包」：引进来就自动生效，不需要你写 `@Bean` | 全文 |
| Bean / 容器 | 交给 Spring 管理的对象。`feign-auth` 的取号器、匹配器、缓存都是 Bean | [3.4](#34-安装后如何确认生效)、[12](#12-扩展点) |
| OpenFeign / Feign | 把 HTTP 调用写成 Java 接口的框架；`@FeignClient` 标注的那个接口就是你要用的客户端 | [4](#4-快速开始) |
| 拦截器（`RequestInterceptor`） | 请求发出前必过的一段代码，`feign-auth` 在这里把令牌塞进 Header | [1.3](#13-一次请求的处理流程) |
| 错误解码器（`ErrorDecoder`） | 收到非 2xx 响应时决定「抛什么异常」的一段代码，`feign-auth` 在这里判断令牌是否过期 | [1.3](#13-一次请求的处理流程) |
| 重试器（`Retryer`） | 决定失败的请求是否再发一次、间隔多久 | [9.7](#97-重试与请求重放) |
| OAuth2 | 一种「先拿令牌、再带令牌访问」的授权协议；本文只用 `client_credentials`（机器对机器）这一种模式 | [6](#6-认证方式) |
| IdP | Identity Provider，发令牌的那台服务器（`token-url` 指向它） | [6](#6-认证方式) |
| `access_token` / 令牌 | IdP 发给你的访问凭证，有效期内可重复使用，过期后要重新取 | [6.5](#65-token-响应解析) |
| `client_id` / `client_secret` | 应用的身份与密码，用来换令牌；配在 `auth.clients[]` 下 | [5.5](#55-authclients) |
| Basic 认证 | 将分别做表单编码的 `client_id:client_secret` 做 Base64 后放进 `Authorization` 头，而不是放进请求体 | [6.2](#62-客户端认证方式client-authentication) |
| TTL | 令牌还能活多少秒；`feign-auth` 用它决定缓存过期时间 | [6.5](#65-token-响应解析) |
| Header | HTTP 请求头，键值对；对端靠它认令牌 | [8](#8-header-注入) |
| authority / `baseUrl` | URL 里的 `scheme://host:port` 部分。`feign-auth` 用它认服务，`base-url` 上的路径另作前缀用 | [7.1](#71-匹配算法) |
| 路径前缀 | `clients[].path-prefixes` / `auth.path-prefixes` 里写的路径开头，用来区分同一 host 下的不同服务或凭证 | [7](#7-路由与匹配) |
| 兜底 / 默认凭证 | 没配路径前缀的那一项，前缀都不命中时用它 | [7.1](#71-匹配算法) |
| 缓存键 | 令牌在缓存里的名字，格式 `{服务名}:{clientId}`；Redis 下还会带 `key-prefix` | [9.1](#91-缓存键) |
| 驱逐（evict） | 把缓存里的令牌扔掉，下次请求重新取号 | [9.6](#96-驱逐冷却与重放) |
| 重放（replay） | 驱逐后用新令牌把刚才那个请求再发一次 | [9.6](#96-驱逐冷却与重放) |
| 幂等 | 同一请求发两次不会造成两次后果；不幂等的接口不能随便重放 | [9.7](#97-重试与请求重放) |
| 锁 / 分布式锁 | 防止多个线程或多个实例同时去取号，只让一个去拿 | [9.3](#93-锁机制) |
| 双重检查 | 拿到锁后再看一遍缓存，避免白取一次号 | [9.4](#94-取号的双重检查) |
| kebab-case | 全小写、用短横线分词的写法，如 `token-url` | [5.10](#510-绑定约定) |
| 宽松绑定 | Spring Boot 允许 `token-url`、`tokenUrl`、`TOKEN_URL` 都绑到同一项；推荐统一写 kebab-case | [5.10](#510-绑定约定) |
| `Duration` | 时长写法：`5s`、`500ms`、`1m` | [5.8](#58-http) |
| 占位符 `${...}` | YAML/注解里引用别处的值，如 `${ORDER_SECRET}` 引用环境变量 | [4.1](#41-最小配置) |
| BOM | 一份「版本清单」依赖，import 之后其它依赖不用逐个写版本号 | [3.2](#32-gradle) |
| optional 依赖 | 不向下传递的依赖：Redis 与 `feign-core` 都是 optional——Redis 在 `provider: redis` 时需自行声明，`feign-core` 由使用方的 `spring-cloud-starter-openfeign` 提供 | [2](#2-环境要求) |
| 启动期 / 请求期 | 启动期失败 = 应用起不来；请求期失败 = 能启动，用到才报错。两者的排查方式不同 | [5.9](#59-校验时机矩阵) |
| 明文 / HTTPS | `http://` 下密钥与令牌在网络上是可读的；`feign-auth` 不检查协议、也不告警 | [6.6](#66-凭据与传输安全)、[14](#14-生产就绪检查清单) |
| nonce / HMAC 签名 | 某些对端要求每次请求带一次性随机数与签名，只能自己实现 `HeaderCustomizer` | [8.3](#83-动态-headerheadercustomizer-接口) |

---

## 许可证

本项目基于 [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) 开源，完整条款见仓库根目录的 `LICENSE` 文件，`pom.xml` 中的 `<licenses>` 声明与之一致。
