# Changelog

## 2.1.0（未发布）

相对 2.0.0 的变更汇总（区间 `2.0.0`…`HEAD`，共 54 个提交）。本次以缺陷修复和安全加固为主：取号失败不再回显 IdP 的原始正文，`base-url` 的路径段从「可穿透的外层前缀」收紧为「服务作用域」，默认重试器只重放读请求，Redis 锁改为可配置重试次数/租期并加入总等待上限，本地锁补上 10 秒等待上限。**无配置键改名**，现有 `feign-auth.*` 配置继续有效；需要动手的只有下面「升级自查清单」列出的几处行为与签名变化。

### 破坏性变更

- **`FeignClientConfig` 的构造器新增 `ObjectProvider<Retryer>` 参数**：该类由使用方挂在 `@FeignClient(configuration = ...)` 上，正常路径下由容器装配，无需改动；手工构造该配置类的地方需要补上该参数
- **starter 不再注册也不再使用业务系统的 `ObjectMapper`**：JSON 读写（取号请求体序列化、令牌响应解析、错误响应体解析）一律改走 starter 自带的 `support/JsonUtils`——固定配置的映射器，不开启 default typing、未知字段仍报错。由此带来三处签名变化：① `FeignAuthAutoConfiguration.objectMapper()` 这个 Bean **被删除**，使用方 `context.getBean(ObjectMapper.class)` 只会拿到业务系统自己的（或报缺失）；② `OAuth2TokenResponseParser` 的公开构造器不再接收 `ObjectMapper`，改为无参；③ `FeignAuthErrorDecoder` 的公开构造器去掉 `ObjectMapper` 参数，`FeignClientConfig` 的构造器同样去掉。**动机**：业务系统对 `ObjectMapper` 的改动（缩进、命名策略、自定义 `Module`）原本会直接改变发给 IdP 的取号请求体——例如开了 `WRAP_ROOT_VALUE` 时请求体会被包成 `{"HashMap": {...}}`。现已彻底解耦
- **默认 `Retryer` 改为只重放读请求（`SafeMethodRetryer`）**：2.0.0 的默认值是 `Retryer.Default(100, 1000, 2)`，它不看请求方法：连接中断（`IOException`）产生的 `RetryableException`，以及令牌过期驱逐后发出的重试信号，都会把 POST/PUT/PATCH/DELETE 一并重放。现只对 `GET` / `HEAD` / `OPTIONS` 应用重试（最多 2 次尝试、初始 100ms、上限 1s），其余方法在 `continueOrPropagate` 里直接抛出，不再重放。依赖「写请求失败自动重试一次」的调用方，需自行声明 `@Bean Retryer`（`@ConditionalOnMissingBean(Retryer.class)` 会为其让位）。OAuth2 令牌过期后的处理也一并收紧：驱逐仍会发生，但只有读请求会被重放；写请求在驱逐后直接抛出 `RetryableException`，不再二次发送（`FeignAuthRetryPolicyTest.expiredWriteTokenIsEvictedWithoutReplayingTheRequest`）。这条结论以默认 `Retryer` 为前提，自行声明的 `Retryer` 仍按自身策略决定
- **`base-url` 的路径段改为限定作用域**：2.0.0 里配置的路径段只是「外层前缀」，请求路径不在其下时前缀匹配会退化为用完整路径比较，目录外的请求仍可能命中同一服务。自 2.1.0 起，`base-url: https://api.x.com/v1` 只匹配 `/v1` 及其子路径；`/v2/orders` 这类目录外请求直接跳过该服务（不参与前缀匹配、兜底与鉴权注入），最终按「未匹配服务」处置。同时，**凭证作用域被限定的服务**（`base-url` 带路径段，或 `base-url` 无路径但凭证按 `path-prefixes` / 非默认 OAuth2 Client 前缀选取）遇到含 `.` / `..` / `;` / `\` / `%2f` / `%3b` 等歧义段的请求路径时，一律不匹配，避免 `/v1/../admin`、`/api/orders/..;/accounts` 这类路径绕过作用域；纯兜底凭证（未配任何前缀、覆盖整个 authority）不受此限制。**单服务、且所有请求都落在 base-url 目录下时无可观察变化**
- **`RedisTokenStore` 公开构造器由 `RedisTemplate<String, Object>` 改为 `StringRedisTemplate`**：`RedisTokenStore(RedisConnectionFactory, Redis)` 保持不变，仅使用方自建模板并调用 `RedisTokenStore(RedisTemplate, Redis)` 重载时需要改类型。存储格式不变（仍是 String 键 + 固定类型 JSON 值），旧缓存无需清理

### 新增

- **`ResolvedService` 新增 `relativeRequestPath` 与三参构造器**：服务匹配时顺带给出「剥离 `base-url` 基础目录后的请求路径」，`FeignAuthRequestInterceptor`（取号）与 `FeignAuthStatusHandler`（驱逐）通过包内 `routePathOr(...)` 使用它，确保取号、驱逐选中的是同一个 OAuth2 Client。原两参构造器保留，纯增量
- **`feign-auth.cache.redis.lock-max-retries`（int，默认 `60`）**：首次获取 Redis 锁失败后的最大重试次数，`0` 表示只尝试一次。启动期校验 `>= 0`
- **`feign-auth.cache.redis.lock-ttl-seconds`（long，默认 `30`）**：成功获取 Redis 锁后的租期（秒），必须 `> 0`。此前该值是硬编码常量
- **`feign-auth.cache.redis.lock-wait-timeout`（Duration，默认 `10s`）**：获取 Redis 锁的最长等待时间，必须 `>= 1ms`。与 `lock-max-retries` 谁先到达就按谁停止；本地锁固定等待 10 秒，不受此项影响

### 变更

- **启动期检查 Redis 锁租期与取号耗时的关系**：Redis 锁是一次性租期（`SETNX uuid EX lock-ttl-seconds`），取号在锁的保护下同步进行；取号耗时超过租期时锁在回调中途就到期了，别的实例能拿到锁并重复取一次号，令牌端点流量翻倍——而这正是这把锁要防的事。取号的最坏耗时是三个 HTTP 超时之和（等连接池 + 建连 + 读响应，三段可以依次耗尽），此前两者之间没有任何约束关系，改了 `socket-timeout` 而没改租期就会踩到。现启动期检查一次，租期不足时打一条 WARN，点名 `lock-ttl-seconds` 与三个超时的实际值。**只告警不拦启动**：这属于「极端情况下可能重复取号」，配置本身仍能工作，拦启动会让升级直接失败。本地锁没有租期（`ReentrantLock` 持有到回调结束），故不检查
- **启动期检查本地锁等待预算与取号耗时的关系**：本地锁的等待上限固定 10 秒且不可配置，而取号的最坏耗时（三个 HTTP 超时之和）默认是 5 + 5 + 10 = 20 秒——慢取号期间同键的并发调用会等锁超时而失败，防击穿逻辑把「等缓存」变成了「等失败」。现 `provider=local` 时启动期检查一次，最坏耗时超过 10 秒即打一条 WARN（**默认配置就会触发**），提示调小 `feign-auth.http.*` 超时。与租期检查同一口径：只告警不拦启动
- **令牌过期重放不再固定等 1 秒**：starter 抛 `RetryableException` 时把 `retryAfter` 从「当前时刻 + 1 秒」改为「当前时刻」，重放随即发生。取号是在重放时同步完成的（新令牌就在那次请求里取到），固定等 1 秒只是白等；「401→刷新→401」的循环本来就由 30 秒驱逐冷却兜住。`retryAfter` 仍保持非 null —— README §9.8 的速查表里记着自定义 `Retryer` 用 `e.retryAfter() != null` 区分「令牌过期重放」与「传输失败」的做法，改成 null 会让那个技巧失效
- **`FeignAuthTokenException` 改为继承 `feign.FeignException`**：远端 4xx/5xx 原本由 Feign 的 `ErrorDecoder` 抛出 `FeignException`（及其 `BadRequest` / `NotFound` 等子类），Starter 换成自有的异常类型会让使用方既有的 `catch (FeignException e)`、`@ExceptionHandler(FeignException.class)` 与按 `e.status()` 分支的逻辑**全部失效**。改为继承后这些代码重新接得住，同时保留 `FeignAuthTokenException` 这个更精确的类型供单独处理。异常本体现在带上状态码、请求与响应正文（`e.status()` / `e.request()` / `e.contentUTF8()` 可用）；`cause` 仍是 Feign 按状态码构造的原始 `FeignException`，既有读 `getCause()` 的代码不受影响。本地失败（锁超时、缓存故障、序列化失败等）没有 HTTP 响应，状态码取 `-1`，与 Feign 自身 `FeignException#errorExecuting` 的约定一致。令牌端点返回非 2xx 时，异常也带上令牌端点的状态码
- **默认重试器不再被应用上下文的 `Retryer` 静默顶掉**：`FeignClientConfig.feignAuthRetryer()` 的条件由 `@ConditionalOnMissingBean(Retryer.class)`（默认 `SearchStrategy.ALL`，会看到父上下文）改为 `@ConditionalOnMissingBean(value = Retryer.class, search = SearchStrategy.CURRENT)`（只查该 Feign 客户端自己的子上下文）。此前应用上下文里任何一个 `Retryer` Bean——哪怕与本 starter 无关——都会让内置的 `SafeMethodRetryer` 不再注册，写请求随之被那个重试器按自身策略重放（`Retryer.Default` 是最多 5 次、涵盖所有方法），重复下单、重复支付都由此而来。现在父上下文的 `Retryer` 仍治理你其它的 Feign 客户端，starter 的「只重放 GET/HEAD/OPTIONS」对未显式覆盖的客户端恒成立；要为某个客户端改用自己的重试策略，把 `Retryer` 声明在该客户端的 `@FeignClient(configuration = ...)` 里即可。**同时新增启动期 WARN**：最终生效的 `Retryer` 不是内置的 `SafeMethodRetryer` 时打一条，点名该情况与非幂等方法被重放的风险
- **`support/JsonUtils` 新增 `readTree(String)`**：把 JSON 文本读成树模型（`JsonNode`），语义与 Jackson 的 `ObjectMapper#readTree` 一致——空输入返回 `null`，非法 JSON 抛 `JsonProcessingException`。供 `OAuth2TokenResponseParser` 与 `FeignAuthStatusHandler` 按字段路径查找响应体使用，取代原先各自持有的 `ObjectMapper`
- **启动期校验 `base-url`**：匹配请求时比较的是 authority（`scheme://host:port`），请求侧必然是带 scheme 与 host 的 http(s) 绝对地址，因此 `base-url` 为空、漏写 scheme、或不是 http(s) 的服务**永远匹配不到任何请求**。这类配置在启动期就按非法值拒绝并点名配置键，理由与 `cache.provider` 一致：否则使用方只会看到「no service config matched」这条与根因无关的消息。消息格式与其余配置项一致，回显原值便于与配置文件逐字对照。**注意**：此前只配 `base-url` 不配其它内容的服务项现在会导致启动失败
- **服务清单的报错输出顺序固定下来**：`FeignAuthProperties.services` 由 `HashMap` 改为 `LinkedHashMap`，保留插入顺序（Spring 绑定把配置合并进字段实例后也仍是 `LinkedHashMap`，不会退化成哈希序）；`FeignAuthRequestInterceptor` 在输出「已配置的服务」清单时额外按服务名排序，使报错文本与 Map 的迭代序解耦——同一份配置的两次报错顺序一致，可直接 diff
- **Redis 锁改为指数退避 + 抖动**：重试间隔从固定 200ms 改为 50ms 起步、每次翻倍，基准值封顶 400ms，并叠加 ±25% 的抖动（实际间隔 300~500ms），避免大量实例在同一时刻重试。抖动叠在基准封顶**之后**——先叠抖动再整体截断的话，基准一封顶间隔就退化成固定的 400ms，恰好抹掉了抖动的意义。新增「回调耗时超过租期」的 WARN（`callable exceeded lock TTL ... another instance may fetch a duplicate token`），提示可能已发生重复取号
- **本地锁增加等待上限**：`LocalLockProvider` 由无界 `lock()` 改为 `tryLock(10s)`，超时抛 `Failed to acquire lock for key: <key>`，中断时恢复 interrupt 标志。此前一个卡死的取号回调会永久占住该分段，拖住同分段的所有服务
- **OAuth2 客户端匹配改为「先扫全部候选、再判并列」**：2.0.0 在遍历途中一遇到同长度前缀就抛 `Multiple OAuth2 clients matched ...`，导致「先出现的短前缀 + 后出现的更长前缀」被误判为冲突。现在记录最终最长前缀，只有真正并列才报错，配置顺序不再影响结果
- **兜底服务匹配改为「最具体 basePath 优先」**：多个 `auth` 未限定前缀的服务命中同一 authority 时，不再直接报 `Multiple fallback services configured`，而是选 `base-url` 路径段最长的那个；只有长度相同才视为歧义
- **错误响应正文读取上限 64 KiB**：`FeignAuthStatusHandler` 读取非 2xx 正文时最多保留 64 KiB（`MAX_ERROR_BODY_BYTES`）。超限或读失败时只保留已读前缀，不据此做响应体状态判定（HTTP 状态码判定不受影响）。此前会一次性读完整正文，超大错误页可占满堆
- **`FeignAuthErrorDecoder` 改为直接委托 `statusHandler.handle`**：2.0.0 是「`handle` 返回 `null` 后再走 `ErrorDecoder.Default`」的两层结构，`FeignAuthErrorDecoder` 自己还持有一个默认解码器字段。现在 `handle` 在内部完成默认解码并始终返回异常，`FeignAuthErrorDecoder` 只保留一次委托，行为不变、少一层分支
- **`FeignAuthRequestInterceptor` 实现 `Ordered`**：返回 `Ordered.LOWEST_PRECEDENCE`，在 Spring 的 `OrderComparator` 排序下排在其他拦截器之后，鉴权头最后注入。同时用 `WeakHashMap<RequestTemplate, Set<String>>` 跟踪本次写入的头（包括鉴权头与 `HeaderCustomizer` 实际改动过的头），每次 `apply` 开头先清理，避免 Feign 重放或模板复用时残留旧凭证
- **请求 URL 解析失败改为快速失败**：`UrlParts.parse` 现在要求「带 host 的绝对 HTTP(S) URL」，并把空路径归一化为 `/`；2.0.0 只拼 `scheme://authority` 与 `getRawPath()`，解析失败时拦截器退化为原始串继续匹配。因此 target 不是 http(s)、或请求路径无法被 `URI.create` 解析（例如含未编码空格、非 ASCII 字面量）时，拦截器直接抛 `FeignAuthConfigurationException("FeignAuth: cannot resolve a valid HTTP(S) request URL")`，不再回退到原始字符串继续匹配
- **动态绝对 URL 按实际目标匹配**：请求路径本身是绝对 URL 时（`UriUtils.isAbsolute`），不再叠加 `feignTarget().url()`，而是直接以该 URL 作为匹配与鉴权目标；`HeaderCustomizer` 若在注入过程中改写目标，会被拒绝并抛 `FeignAuthConfigurationException`
- **令牌响应字段类型校验收紧**：只接受非空白文本或数字（数字按 `asText()` 取用），布尔值、对象、数组一律视为无效。未配置 `token-field` 时跳过无效候选继续尝试 `access_token` / `accessToken` / `token`；显式配置的路径无效则直接抛错，不回退默认字段（避免静默拿到另一个令牌）。`expires_in` 一侧的口径不变：仍接受数字或可解析为整数的字符串
- **令牌 TTL 不再塌缩到 1 秒**：此前 `expire-ahead-seconds` 一旦大于等于 `expires_in - 1`，生效 TTL 就被压到 1 秒——缓存每存活一秒就要重新取号，令牌端点被打爆。现给生效 TTL 加下限：**令牌存活期的 1/10**（至少 1 秒）。例：有效期 60 秒、提前窗口 60 秒时，TTL 由 1 秒变为 6 秒；有效期 3600 秒、提前窗口 60 秒等常规配置**不受影响**（TTL 仍是 3540 秒）。同时对「提前刷新窗口大于令牌有效期能支撑的范围」的配置在取号时打一条 WARN，点名配置键 `feign-auth.services.<name>.auth.expire-ahead-seconds` 与实际数值；同一个 `expire-ahead-seconds` 取值只提醒一次（去重按配置值而非 `expires_in`，后者可能是随时间递减的剩余寿命，用它做键会让告警随每次取号重复出现）
- **取号异常脱敏**：非 2xx 只保留状态码与标准 OAuth2 错误码（`invalid_request` / `invalid_client` / `invalid_grant` / `unauthorized_client` / `unsupported_grant_type` / `invalid_scope`），不再回显 `error_description` 或原始正文；传输/解析失败只保留异常类型，`cause` 换成只带异常类名、不含原始 message 的同类型异常。非法 `token-url` 的文案改为 `Invalid token-url for service '<name>'`（不再拼接原值），close 失败只记异常类型
- **`TokenFetcher` 缓存读写异常统一收敛**：存储层的 `RuntimeException` 包装为 `FeignAuthTokenException`（`token cache read failed` / `token cache write failed`），已归类的 `FeignAuthTokenException` / `FeignAuthConfigurationException` 原样透传。此前 Redis 故障会以裸 `RuntimeException` 穿到业务代码
- **已归类的取号异常不再被二次包装**：`LocalLockProvider`、`RedisLockProvider` 与 `FeignAuthRequestInterceptor` 原先统一 `catch (Exception)` 后包成 `FeignAuthTokenException`，配置错误（如缺 `token-url`）会被套上一层「failed to obtain token」，调用方按异常类型分流时只能看到外层。现在两类自带异常原样抛出，其余异常仍只包装一次并保留直接 `cause`
- **`RedisTokenStore` 读取时校验过期**：读到空串返回 `null`；读到已过期令牌先删除再返回 `null`，避免把过期令牌交给调用方

### 文档与元数据

- **README 第 9.8 节重写为「重放策略：默认、关闭与按客户端定制」**：补齐「重试器的作用域是 Feign 客户端而不是第三方服务」「默认 `SafeMethodRetryer` 的行为表」「数组顺序是硬要求（写反会启动失败而非静默降级）」「三个常用场景（完全关闭 / 允许写请求重放 / 只改次数与退避）」「进阶：按方法或按目标服务分派」「四个坑（`new Retryer.Default()` 无参是 5 次尝试、`clone()` 必须返回新实例、令牌过期重放不再额外等待、数组顺序）」「速查表」
- **wiki 修正 Redis 取锁等待时长的口径**：`Core-Flows` / `Class-Reference` / `Module-Guide` 原先写「取锁重试 60 次 × 200ms（约 12s）」，与实现不符——退避是 50ms → 400ms 的指数退避，等待总时长受 `lock-wait-timeout`（默认 10s）约束，与 `lock-max-retries`（默认 60）谁先耗尽就按谁停止；按默认配置 10s 超时先到，约 26 次重试后放弃，60 次上限用不到。README 第 9 节的表述本就正确，未改动
- **`additional-spring-configuration-metadata.json` 随行为变化同步**：`base-url` 改为「scheme/host/port 与可选基础路径共同限定凭证作用域」；`token-url` 明确「不再拦截、也不再告警」；`expired-token-statuses` 说明驱逐后是否重放取决于所配置的 `Retryer`；`response-status-field` 要求正文完整且不超过 64 KiB；`token-field` 说明只接受非空白文本或数字、显式配置无效时不回退默认字段；`clients[].path-prefixes` 明确是相对基础路径的前缀；`auth.path-prefixes` 与 `clients[].path-prefixes` 补充「null / 空白条目启动期拒绝，匹配所有路径请显式写 `/`」；新增 `lock-max-retries` / `lock-ttl-seconds` / `lock-wait-timeout` 三个 Redis 锁配置项

### 修复

- **认证头被静默顶掉**：业务请求的写入顺序是「先写认证头 → 再跑 `request-headers` 与 `HeaderCustomizer`」，而合并进 `RequestTemplate` 时是「先清除同名 Header 再写入」——定制器（或同名的静态 `request-headers`）一旦用了认证头的名字，刚注入的凭证就被顶掉，请求带着错误凭证发出、远端只回 401，本地没有任何线索。现检出后记一条 WARN，点名是哪个头、哪个服务。覆盖方的值仍然生效（那是使用方的本意，starter 不替它改回去），头名按大小写不敏感比较
- **业务状态码被当成 HTTP 状态码**：用 `response-status-field` 判定令牌过期时，命中的是业务状态码（如 `10001`）。此前它被直接写进 `FeignAuthTokenException` / `RetryableException` 的状态码，于是 `e.status()` 返回业务码、而 `e.getCause().status()` 返回 HTTP 码，两者对不上，与 README「`e.status()` 是远端真实状态码」的契约冲突。现异常本体的状态码一律取 `response.status()`（HTTP 状态码），业务状态码只保留在消息里（`returned 10001, ...`）
- **`FeignAuthTokenException` 在 Feign 11.10 下编译失败**：feign-core 11.10 把 `FeignException` 带正文的构造器从 5 参改成 6 参（多一个 `responseHeaders`），此前继承的 `super(status, message, request, cause, body)` 只存在于 10.7.4——CI 的 `Boot 2.7.18 + Feign 11.10` 腿直接编译失败。现改用两版共有的 4 参构造器 `(status, message, request, cause)`，正文由 starter 自己保存，并覆写 `content()` / `responseBody()` / `contentUTF8()`（父类的这三个方法直接读它自己的私有字段，不会转调子类，必须自己实现）。对外行为不变：状态码、请求、正文照旧可读。**注意 `FeignException.content()` 在 10.7.4 与 11.10 里都已废弃**（官方推荐用 `responseBody()`）：starter 内部取正文一律走 `responseBody()`；`content()` 的覆写仅为兼容既有使用方保留（否则 `e.content()` 会退化成 `null`），并标注 `@SuppressWarnings("deprecation")`
- **动态请求地址取号/驱逐选错 Client**：请求路径来自绝对 URL 或 `@FeignClient` 动态 target 时，拦截器此前用「target 前缀 + 方法路径」推导，取号与驱逐却用完整请求路径，二者在 `base-url` 带目录时会得到不同结果，导致 401 时驱逐不到对应缓存。现统一走 `ResolvedService.routePathOr(...)`
- **服务凭证作用域越界**：`base-url` 的路径段不再允许「目录外请求穿透匹配」。**凭证作用域被限定的服务**（`base-url` 带路径段，或 `base-url` 无路径但凭证按 `path-prefixes` / 非默认 OAuth2 Client 前缀选取）遇到含 `..`、`;`、`%2f`、`%3b`、`\` 等歧义段的路径时也不会命中——纯兜底凭证（未配任何前缀、覆盖整个 authority）不受此限制，其作用域本就覆盖全部路径。修复前 `https://api.x.com/v1` 的凭证可能被发往 `/v2/...` 或 `/v1/../admin`；无路径配置下 `/api/orders/../accounts`、`/api/orders/..;/accounts` 这类路径也可能换到另一前缀的目录
- **默认重试器重放写请求**：见「破坏性变更」第三条。修复前 POST 在连接中断时可能被执行两次
- **取号失败泄露敏感信息**：IdP 的 `error_description`、原始响应正文、异常 message 可能包含 client_secret 或令牌片段，现已从对外异常中移除，仅保留状态码、标准错误码与异常类型
- **`RedisTokenStore` 把过期令牌当有效值返回**：缓存键的 Redis TTL 与令牌自身的 `expireAt` 可能不一致（时钟漂移、手动改 TTL），此前读到过期令牌仍会注入请求，表现为持续 401。现在读取时主动判断并删除
- **`TokenFetcher` 缓存异常类型不一致**：Redis 连接失败等 `RuntimeException` 此前直接抛给业务方，调用方按 `FeignAuthTokenException` 统一降级时接不住。现已包装
- **OAuth2 客户端冲突误报**：见「变更」第十条。修复前配置顺序会影响是否报 `Multiple OAuth2 clients matched`
- **兜底服务冲突误报**：见「变更」第十一条。修复前同一 authority 下配置两个兜底服务会直接启动/请求失败，即使其中一个 `base-url` 更具体
- **取号客户端重放 IdP 的 Cookie**：内置 HttpClient 此前未关闭 Cookie 管理，Apache HttpClient 默认的 `BasicCookieStore` 是进程级共享的——某个 IdP 在取号响应里下发的 `Set-Cookie`（会话、负载均衡亲和）会被自动重放进之后**所有**取号请求，包括其他服务/客户端的凭证请求，会话串用且请求可能被绑到 IdP 的固定节点。现 `disableCookieManagement()`：不保存、不回传任何 Cookie，取号请求之间彼此独立
- **空白路径前缀悄悄变成兜底**：`auth.path-prefixes` / `clients[].path-prefixes` 里的 null、空串或纯空白条目归一化后落进 `/` 兜底分支——一条笔误的空串会让该凭证悄悄匹配所有路径，扩大凭证的使用范围且无任何提示。现在启动期按非法配置拒绝，消息点名到具体键（客户端前缀细化到 `clients[i]` 下标）；要匹配所有路径请显式写 `/`。**注意**：此前含空白前缀条目仍能启动的配置现在会启动失败
- **过期/坏值令牌清理误删并发写入的新令牌（W2 窗口）**：两个内置 `TokenStore` 读到过期条目、Redis 读到无法反序列化的坏值时都是无条件 `remove(key)` / `DEL`——判断期间另一个线程/实例完成刷新并写入新令牌时，这次清理会把**新令牌**删掉，下一个请求只好再取一次号。现改为「比对后删除」：本地缓存用 `ConcurrentHashMap.remove(key, token)` 只摘掉读到的那个条目；Redis 用 Lua 脚本 `GET → sha1hex 比对 → DEL`，过期条目与坏值都走它，仅当键里仍是刚读到的值才删除，且期望值只传 SHA-1 摘要、令牌明文不进命令日志。模板层读取失败时拿不到原始值比对，改为只记 WARN 不删除、交给键 TTL 兜底。后果原本只是多一次 IdP 调用（有 30s 驱逐冷却兜底），此修复消除该窗口
- **迟到 401 驱逐掉别人刚刷新的令牌（P2-4）**：在途请求超过 30 秒冷却窗口后才带着 401 返回时，`invalidateToken` 只认缓存键、不认令牌值，会把缓存里**已被其他线程/实例刷新**的新令牌一并删掉——新令牌随后再取一次号，IdP 调用量翻倍，而冷却窗口（30 秒内）对此无能为力。现在驱逐按值比对：`TokenStore` 新增 `remove(key, expectedAccessToken)`（Java 8 `default` 方法，默认委托旧的无条件删除，自建 store 行为不变）；本地缓存按 `accessToken` CAS 删除，Redis 用 Lua 脚本 `GET → cjson.decode → sha1hex(accessToken) 比对 → DEL`（兼容带 `@class` 的旧条目，期望值只传摘要）。状态处理器从**最终**请求的鉴权头取本次实际发送的令牌（头名按 `auth.resolveHeaderName()` 大小写不敏感匹配，按 `token-prefix` 剥离；取不到则退化为无条件删除）。驱逐结果细分为 `EvictionOutcome` 四态：`EVICTED` 重放并起算冷却；`REFRESHED_ELSEWHERE`（缓存里是别的令牌）不删除、不写冷却，但仍重放一次并给出新文案 `OAuth2 token already refreshed elsewhere`；`SUPPRESSED` / `ABSENT` 保持原有不可重试语义
- **空白配置值不再原样拼进请求（P2-5）**：`request-fields.client-id` / `client-secret` 配成空白时，此前会拼出空参数名（`""=id`），IdP 收不到 `client_id`；`clients[].grant-type` 为空白时会发出空的 `grant_type`；`token-prefix: " "` 会把一个空格拼到凭证前面。这与 `header-name` / `token-header` 早已使用的 `defaultIfBlank` 口径不一致。现四处统一为「空白与未配置同义」：字段名回退 `client_id` / `client_secret`，grant-type 回退 `client_credentials`，空白前缀视为无前缀。`token-prefix` 的非空白值仍原样保留（`"Bearer "` 的尾随空格有意义，不做 trim）；注入侧与 401 驱逐侧的剥离口径同步

- **Redis 锁的取锁故障被误报成「锁内执行失败」（P2-2）**：`tryLock` 里 Redis 故障（`setIfAbsent` 抛 `DataAccessException`）此前被外层统一的 `catch (Exception)` 接住，消息是 `Error executing with lock for key: ...`——读起来像取号回调失败，实际锁根本没拿到，排查方向被带偏。现取锁循环单独收敛为 `Failed to acquire lock for key: ...`（`cause` 保留原始异常），只有回调内的异常才报 `Error executing with lock`。同时把租期超限 WARN 挪进 `finally`：此前只在 `callable.call()` 正常返回后判定，回调抛异常时即使已超租期也不记录，而这正是最需要提示重复取号风险的场景

### 测试

- 新增 `FeignRedisIntegrationTest`（真实 Redis 下的令牌缓存与锁）、`FeignAuthEffectiveTargetTest`（动态 target / 绝对 URL）、`FeignAuthRetryPolicyTest`（只重放读请求）、`OAuth2ExceptionPropagationTest`（异常类型与脱敏）、`JsonUtilsTest`；扩充 `LocalLockProviderTest` / `RedisLockProviderTest`（等待超时、退避与租期告警）；`LocalTokenStoreTest` / `RedisTokenStoreTest` 补 W2 并发刷新用例（本地用 mock 令牌在 `isExpired()` 求值期间写入新令牌；Redis 断言过期条目与坏值都走比对脚本、钉住 SHA-1 参数、模板层读失败不删除），`FeignRedisIntegrationTest` 补过期条目与坏值「比对后删除」的真实 Redis 用例（CI 腿执行）；`TokenFetcherTest` 补 `EvictionOutcome` 四态（按值命中、已刷新、缺失退化），`FeignAuthStatusMessageTest` 补「从最终请求头取实际令牌」与 `already refreshed elsewhere` 文案用例，`FeignRedisIntegrationTest` 补按 accessToken 比对的真实 Redis 用例
- 取号相关测试统一在用例结束时关闭自建的 `OAuth2TokenRequestClient`（单个关闭失败不阻断其余清理），仅验证路由与缓存驱逐的用例改用模拟客户端，不再启动真实连接池与回收线程
- 全量测试 `Tests run: 368, Failures: 0, Errors: 0, Skipped: 1`（`target/surefire-reports` 汇总，25 个测试类）；CI 的四个组合（JDK 8 / 17 × Boot 2.2.5 + Feign 10.7.4 / Boot 2.7.18 + Feign 11.10）均已跑通

### 2.1.0 升级自查清单

- [ ] **确认默认重试行为**：默认 `Retryer` 现在只重放 `GET` / `HEAD` / `OPTIONS`。若你的写请求依赖失败自动重试，请声明自己的 `Retryer` Bean；OAuth2 令牌过期时写请求仍会驱逐缓存，但不再重放（读请求仍重放一次）
- [ ] **核对 `base-url` 是否带目录**：带路径段的配置现在只匹配该目录及其子路径，目录外请求会按「未匹配服务」处理。若此前依赖「目录外也能命中」，请把 `base-url` 改成不含路径的 authority，或用多个服务配置拆分
- [ ] **检查自建 `RedisTokenStore` 的模板类型**：`RedisTokenStore(RedisTemplate<String, Object>, Redis)` 已改为 `RedisTokenStore(StringRedisTemplate, Redis)`。仅用 `RedisConnectionFactory` 构造的项目不受影响
- [ ] **Redis 锁新增三个配置项**：`lock-max-retries`（默认 60）、`lock-ttl-seconds`（默认 30）、`lock-wait-timeout`（默认 10s）。不配置时总等待上限为 10s（2.0.0 约为 60 × 200ms ≈ 12s）；按默认退避节奏（50ms 起步、每次翻倍、基准封顶 400ms 再叠加 ±25% 抖动），60 次重试最坏约 29s（50 + 125 + 250 + 500 + 56 × 500），因此默认 `lock-wait-timeout` 会先到；需要更长等待时显式调大该值
- [ ] **本地锁等待上限固定 10 秒**：`cache.provider: local` 下取号回调卡死会在 10 秒后抛 `Failed to acquire lock for key: ...`，不再无限阻塞
- [ ] **清理 `path-prefixes` 里的空白条目**：null / 空串 / 纯空白的前缀条目现在启动期直接拒绝（此前静默变成匹配所有路径的兜底）。要匹配所有路径请显式写 `/`
- [ ] **确认请求 URL 始终可解析为绝对 HTTP(S) 地址**：target 不是 http(s)，或路径里含未编码空格、非 ASCII 字面量时，2.0.0 会回退到原始字符串继续匹配（匹配不到时按 `fail-on-no-match` 决定抛错或放行），现在直接快速失败；这类调用方需先对路径做百分号编码
- [ ] **核对 `expire-ahead-seconds` 与令牌有效期的关系**：生效 TTL 现在以「令牌存活期的 1/10」为下限（至少 1 秒）。若你此前把 `expire-ahead-seconds` 配得接近甚至超过 `expires_in`，令牌缓存寿命会被自动抬高（例：有效期 60 秒、提前窗口 60 秒，TTL 由 1 秒变为 6 秒），取号频率下降但令牌可能在真正过期前被换掉；建议按令牌真实有效期重新设定该值，启动后的 WARN 会点名配置键 `feign-auth.services.<name>.auth.expire-ahead-seconds` 与生效 TTL（`<name>` 为占位符，不点名具体服务）
- [ ] **非 https `token-url` 不再有 WARN**：如仍需要该提示，请在配置审计或日志侧自行补充
- [ ] **`WarnThrottle` 相关日志量**：`fail-on-no-match: false` 时「未匹配服务」现在每请求一条 WARN，请确认日志采集侧能承受
- [ ] **认证头被覆盖时新增一条 WARN**：业务请求的认证头若被同名的静态 `request-headers` 或 `HeaderCustomizer` 顶掉，现在每请求记一条 WARN（不按服务或头名去重）。若你的定制器本就有意替换认证头，请确认日志量；不需要该提示时按 logger 名 `io.github.devoracode.feignauth.feign.FeignAuthRequestInterceptor` 调级即可
- [ ] **`TokenEndpointWarnings` 已删除**：按 logger 名 `io.github.devoracode.feignauth.oauth2.TokenEndpointWarnings` 配置的级别或路由会失效；「凭据进查询串」的 WARN 现由 `OAuth2TokenRequestClient` 每次取号记一条
- [ ] **`OAuth2AccessTokenRedisSerializer` 已删除**：直接引用该类的代码需改用 `JsonUtils`；Redis 中的旧条目仍可读取

---

## 2.0.0（已发布，2026-10-19，tag `2.0.0`）

相对 1.19.0 的变更汇总（配置根键改名与取消全局 `auth` 层、`spring-boot-starter-data-redis` 改为 optional、两处缺陷修复与若干内部重构）。主版本号来自这次破坏性变更：Renovate / Dependabot 一类工具把 minor 当安全升级自动合入，而旧键失效后应用能正常启动、只在每个请求运行期抛异常，主版本号是唯一挡得住的信号。

### 破坏性变更

- **配置根键由 `feign` 改为 `feign-auth`**：`feign` 命名空间属于 OpenFeign 自己（`feign.client.*`、`feign.httpclient.*`），本 starter 此前挂在同一个根键下容易被当成 Feign 的配置。改前缀后**旧键静默失效**：`@ConfigurationProperties` 绑不到任何服务，`services` 为空，每个请求都按「未匹配到服务」抛 `FeignAuthConfigurationException`——升级时整片配置必须一起改名，不能只改一部分
- **取消全局 `auth` 这一层**：`feign.auth.cache.*` / `feign.auth.http.*` / `feign.auth.fail-on-no-match` 上提为 `feign-auth.cache.*` / `feign-auth.http.*` / `feign-auth.fail-on-no-match`。这一层此前只是容器，里面既没有鉴权方式也没有凭证（各服务的鉴权配置一直在 `feign.services.<name>.auth` 下），多套一层只让键名更长
- **公共 API：`FeignAuthProperties.GlobalAuth` 内部类连同 `getAuth()` / `setAuth()` 删除**，全局配置改由 `FeignAuthProperties` 自身的 `getCache()` / `getHttp()` / `isFailOnNoMatch()` 暴露。仅在使用方自定义 `@Bean FeignAuthProperties` 并读写过全局层时受影响，纯 YAML 配置不受影响
- **`spring-boot-starter-data-redis` 改为 `optional`，不再传递引入**：此前只要加了本 starter，Spring Data Redis 与 Lettuce 就会被一并拖进 classpath，即使配置的是默认的 `cache.provider: local`。自 2.0.0 起，用 `provider: redis`（Redis 缓存与 Redis 分布式锁）必须在使用方自己的 POM 里显式声明 `org.springframework.boot:spring-boot-starter-data-redis`；漏声明时容器内没有 `RedisConnectionFactory`，启动即抛 `FeignAuthConfigurationException` 并点名 `feign-auth.cache.provider=redis` 与两种修法，不会静默退回本地缓存。只用 `local` 的项目不受影响，且能从中排除 Spring Data Redis。配套改动：两个 Redis Bean（`redisTokenStore` / `redisLockProvider`）从 `FeignAuthAutoConfiguration` 外层类移入 `@ConditionalOnClass(RedisConnectionFactory.class)` 守卫的嵌套类 `RedisCacheConfiguration`——外层类上的 `@ConditionalOnClass` 挡不住 Spring 对同类其他 `@Bean` 做类型解析时的整趟 `Class.getDeclaredMethods()` 反射，缺省依赖时会直接抛 `ClassNotFoundException`，连 `provider: local` 的应用都起不来（实测：改造前摘掉 redis jar 后启动失败，改造后 `local` 正常启动、`redis` 按上述信息快速失败）

> 下方 1.19.0 一节按发布时的键名书写（`feign.auth.*` / `feign.services.*`）；自 2.0.0 起这些键统一改挂 `feign-auth.*` 前缀，语义与行为不变，仅键名。

### 新增

- **`PathUtils.parseBaseUrl(String)` 与结果类型 `PathUtils.BaseUrlParts`**（`@since 2.0.0`）：一次解析同时给出 `scheme://host:port` authority 与归一化后的路径段，省掉同一 URL 串被 `URI.create` 解析两遍。**纯增量公共 API**：既有 `normalizeBaseUrlAuthority` / `baseUrlPath` 的签名与语义不变，改为它的薄封装；`BaseUrlParts.EMPTY` 表示空白或无法解析的输入（authority 为 `null`、路径段为空串），两个派生值的回退彼此独立。目前的消费方是 `ServiceMatcher`

### 变更

- **IDE 配置元数据与 README 同步改名**：`additional-spring-configuration-metadata.json` 里全部条目（含 `groups`）改挂 `feign-auth` 根键，全局 `cache` / `http` / `fail-on-no-match` 不再嵌套在 `auth` 组下；README 各处示例与 `${feign-auth.services.<name>.base-url}` 占位符写法同步

### 修复

- **取号成功后的连接归还失败不再作废令牌**：`OAuth2TokenRequestClient.execute` 原先用 try-with-resources，`response.close()` 抛出的 `IOException` 会被同一个 `catch` 接住改写成 `FeignAuthTokenException("Token request failed: …")`——正文已经解析成有效令牌，却因为连接层收尾失败而整次取号失败。现在响应在 `finally` 里显式关闭，关闭失败只记一条 WARN（`Failed to close token response: …`），取号结果不受影响；请求本身失败时主因仍按原样抛出，此前挂在异常上的那条 close 抑制异常改为进日志。确定触发场景：非 2xx 且正文未读满 64 KiB 上限的响应（连接不可复用，close 时销毁连接）
- **响应体读取中断后远程正文不再丢失**：`FeignAuthStatusHandler` 检查 `response-status-field` 时若在读流中途遇到 `IOException`，原先只打 WARN 且不重建 `Response`，而流已被消费掉一部分，后续 `FeignException.errorStatus` 只能读到所剩无几的尾巴甚至空正文，排障时看不到 IdP/服务返回的错误内容。现在无论读取是否完整，都把已读到的字节回灌进 `Response`（WARN 文案不变）。令牌过期判定仍只用完整读到的正文：读取中断的响应按普通远程错误处理，不据此清缓存重放

### 说明（对使用方无可观察差异）

- **URL 拆解口径收敛到 `UrlParts`**：`FeignAuthRequestInterceptor` 与 `FeignAuthStatusHandler` 各写一遍 `scheme://host:port` + 路径的拆解逻辑，现已抽为包内 `UrlParts.parse`，两侧对无法解析的 URL 仍各走自己的兜底（拦截器按未匹配处理、状态处理器按「未匹配服务」报错），异常类型与文案不变
- **HTTP 状态码的对外说明文案改为表驱动**：`adviceFor(int)` 一处定义，新增状态码只需加一行；`FeignAuth: service 'x' returned 401, …` 等文案逐字节不变，异常类型仍为 `FeignAuthTokenException` 且 cause 保留原始 `FeignException`
- **热路径上 `AuthType` 每请求只解析一次**：`isApiKey()` / `isOAuth2()` 每次调用都要重扫一遍 `AuthType.values()`（含数组克隆与 `trim()`），而 `Enum.values()` 每次返回新数组。现在拦截器与状态处理器各解析一次后复用同一结果（实测单次请求的解析次数由 5 次降到 4/3 次）。公开的 `Auth.isOAuth2()` / `isApiKey()` / `isFallback()` / `resolveHeaderName()` 契约与逐次解析行为保持不变，未改动
- **`FeignClientConfig` 不再在构造期解析 `TokenFetcher`**：只持有 `ObjectProvider`，由各 `@Bean` 方法按需 `getIfAvailable()`，装配顺序上的差异不影响最终注入结果
- **最后一处 `toLowerCase()` 补 `Locale.ROOT`**：`OAuth2TokenRequestClient` 的 `method` 归一化与本类另外两处（`scheme`、`mimeType`）口径一致。**无可观察行为变化**：实测 `"GET"` / `"POST"` 在 tr/az/lt/ru 四种默认 Locale 下归一化结果与 `Locale.ROOT` 完全相同（土耳其语陷阱只在字母 I/i 上，方法名里没有），这条属于防御性统一，不是缺陷修复
- **`OAuth2TokenRequestClient` 拆出三个 package-private 协作类**：此前 480 行 / 24 个方法把参数组装、Content-Type 协商、响应读取、安全告警混在一类，纯逻辑只能通过本地 HTTP Server 的集成测试间接覆盖。现在依次抽出 `TokenResponseBodyReader`（读流、64 KiB 上限、charset 解析）、`TokenRequestContentTypeResolver`（Content-Type 协商与请求体编码）、`TokenRequestParameters`（参数组装与走 Basic 时的凭证剥离，字段名口径由类内一对方法单点给出）。客户端 480 行 / 24 方法 → 309 行 / 14 方法，方法体逐行搬运：异常类型与全部文案（两条 `FeignAuthConfigurationException`、`Serialize token request failed`、`Token response exceeds 65536 bytes…`）、`ContentType.parse` 的 `IllegalArgumentException | ParseException` 双接、`StringUtils.defaultString` 的「null 兜底、空串保留」语义全部保持不变。两条取号安全告警抽为 `TokenEndpointWarnings`（见 1.19.0 一节「安全」）。公开面未动：两个构造器的参数与四条 `Assert.notNull`、可覆写的 `requestToken(...)`（测试里有 `CountingTokenRequestClient extends OAuth2TokenRequestClient`）、包内可见的测试缝构造器、`close()` 由容器推断 `destroyMethod`
- **`HeaderManager.applyRequestHeaders` 空管线不再分配 `HttpHeaders`**：本方法每个业务请求都执行一次，而「既没配 `request-headers`、也没注册 `HeaderCustomizer`」正是默认配置——旧写法仍会 `new HttpHeaders()` 再做两趟空遍历。现在这种情况下直接返回，`RequestTemplate` 上的 header 一个不多一个不少（实测单次调用 **240 B / 39 ns → 0 B / 1 ns**；配了 1 条静态 header 1484 B、有定制器但 `supports` 返回 false 360 B 两组对照不变）。同一测法：JDK 17 下 `getThreadAllocatedBytes` 预热 30 万次、测 200 万次，复用同一个 `RequestTemplate` 以隔离被测方法；逃生分析不会消掉这个空对象，所以分配是真实发生的。**`buildTokenHeaders` 刻意不做同样的短路**：它必须返回可变 `HttpHeaders` 交给调用方（`applyClientSecretBasic` / `copyHeaders` 会往里写），没有「什么都不用做」的分支。补 `HeaderManagerTest.emptyPipelineLeavesTheTemplateUntouched` 把这条可观察契约钉住，JDK 8 / 17 两腿 216/216 绿
- **`FeignAuthStatusHandler` 的 `resolved → service → auth` 三段判空收敛为一条**：同一个链式判定在 `needResponseBodyCheck`、`detectExpiredTokenStatus`、`isExpiredTokenStatus`、`authTypeOf` 四处各写一遍，现统一由私有 `authOf(ResolvedService)` 给出（任一段缺失返回 `null`，由各调用方决定后果），`isExpiredTokenStatus` 的首参相应改为 `Auth`。四处判定的输入输出、异常类型与日志文案全部不变；`detectExpiredTokenStatus` 里 `auth == null` 与 `bodyBytes` 为空两个判定的先后次序对调（两者之间无副作用、结果同为返回 `null`）。方法均为 `private`，公共签名不动
- **两处测试反射就地标注了依赖点**：`ServiceMatcherTest` 反射读 URL 派生值缓存钉住「同一 URL 不重复解析 + 256 条上限」、`FeignAuthErrorDecoderTest` 反射向 `lastEvictionMillis` 塞 60 秒前的时间戳覆盖「冷却已过」分支。两条不变量都没有对外契约可观察（记忆化前后结果相同；冷却窗口硬编码 30 秒且无时钟注入口，「冷却期内不驱逐」那一半已由 `TokenFetcherTest` 走公开 API 覆盖），也没有可接受的时间旅行替代（`Thread.sleep(30_000)` 不做考虑，注入时钟要给 public 的 `TokenFetcher` 构造器加参、属公共 API 破坏性变更），故保留反射并在生产字段与测试辅助方法两侧互相点名；字段改名时反射当场抛 `NoSuchFieldException`，不会静默漏
- **base-url 的两个派生值改为一次解析、一个缓存**：`ServiceMatcher` 此前用 `authorityCache` / `basePathCache` 两个 `Map` 分别记忆化 `scheme://host:port` 与配置路径段，同一个 URL 串首次出现要被 `URI.create` 解析两遍。现在 `PathUtils.parseBaseUrl` 一次解析同时给出两个值（新增 `@since 2.0.0` 的公开结果类型 `PathUtils.BaseUrlParts`，见新增节），既有的 `normalizeBaseUrlAuthority` / `baseUrlPath` 改为它的薄封装（**签名与语义逐字节不变**，包括两个派生值各自独立的回退口径：authority 取不到返回 `null`、basePath 取不到返回空串，所以 `"orders"` 这类相对 URL 仍能得到 `/orders`），`ServiceMatcher` 只留一个 `urlCache` 并删掉 `computeAuthorityKey`。同一测法（JDK 17 `getThreadAllocatedBytes`，16~200 个服务、每轮换新 matcher 保证被测调用面对「该 URL 尚未解析过」）实测：**首次解析 1039 B / 3032 ns → 688 B / 2682 ns**（省掉一次 `URI.create` 及其派生对象），**热路径（缓存全命中，即每个业务请求实际走的那条）440 B 不变**、323 ns → 294 ns 属噪声区间。**需要记录的口径变化**：上限 256 条由两个缓存各自持有改为共用一个总额，且现在请求 URL 与配置 URL 争同一份额——某个配置 `base-url` 若在 256 个不同 target URL 之后才首次被使用，它的派生值不再入缓存、每次请求重解析（纯函数、结果不变，只多耗时；旧实现里 `basePathCache` 只收配置 URL、几乎不会饱和，`authorityCache` 已有同样特性）。`ServiceMatcherTest` 反射读的字段名随之内核化为 `urlCache`
- **补测试**：`LocalTokenStore`（过期驱逐、`remove` 返回值、按 key 隔离）、`OAuth2ClientMatcher`（最长前缀优先、重复斜杠归一、段边界、默认 Client 兜底、四条 fail-fast 文案）；`TokenFetcherTest` 从 `token` 包归位到 `oauth2` 包（与被测类同包，改用包内可见方法）
- **补测试：`token-field` 点分路径**：配置键 `feign-auth.services.*.auth.token-field` 自 1.x 起就有，但 `OAuth2TokenResponseParserTest` 原有 16 个用例全部传 `tokenField = null`，`resolveTokenByPath` 的逐段下钻一条分支都没被执行过。现补 11 个用例（该类 16 → 27，全套 218 → 229，JDK 8 / 17 两腿全绿），钉住：根级单层路径命中、点分路径**没有** expires_in 那样的三层上限、中间段是标量或数组时按「找不到」处理（`data[0].token` 这类下标写法同理）、叶缺失／叶是对象／叶是空白串都归同一条 `Token field 'x' not found or blank in response`、**叶是数字时按 `asText()` 取用**（既有口径，非本次改动）、`String.split` 丢尾空段导致 `"data."` 实际只解析到 `"data"`、查找用 `trim()` 后的路径而**异常文案保留配置原值**、只填空白等于没填（仍走 `access_token`/`accessToken`/`token` 默认顺序）、显式配置未命中**不会**回退默认字段（否则会静默拿到另一个令牌）、响应体是数组根时无从下钻。所有用例直接调 `parse(...)`，不依赖 HTTP 桩。**刻意未覆盖**：叶节点是 JSON `null` 或布尔值时的取值口径——这两个分支的结果取决于 Jackson `asText()` 对各 `ValueNode` 子类的输出，本次未做验证、也没有据此写断言；且「字符串 `\"null\"` 能不能当作有效令牌」本身是行为决策，改动会改变可观察行为，需单列讨论

### 构建与 CI（只影响开发侧，使用方无感知）

- **发布专属插件收进 `release` profile**：`maven-source-plugin` / `maven-javadoc-plugin` / `maven-gpg-plugin` / `central-publishing-maven-plugin` 四个从默认 `<build>` 整体搬进 `<profile>release`，默认构建只剩 compiler / surefire / spotless。此前 `maven-gpg-plugin` 的 `sign-artifacts` 绑在 `verify` 阶段，本地跑 `mvn verify` 就要有签名密钥；更早还会先卡在 javadoc——实测 JDK 17 下 `mvn clean package` 直接 BUILD FAILURE（`HeaderManager.java:21`、`PathUtils.java:14` 的 `heading used out of sequence: <H3>` doclint 错误），gpg 还没轮到。**改后实测**：JDK 17 不带 profile `mvn clean install` → 215/215 绿、只产出主 jar、日志里没有任何发布插件的 goal；JDK 8 带 `-Prelease` `mvn clean package` → 主 jar + `-sources.jar` + `-javadoc.jar` 三件齐全、发布产物形态与拆分前一致。发布工作流相应改为 `mvn --batch-mode deploy -DskipTests -Prelease`（不带 `-Prelease` 只会 build 出未签名的裸 jar）。注意 doclint 只在 JDK 9+ 触发，**把发布工作流的 JDK 升到 17 会立刻撞红**，那两处 `<h3>` 仍列为待决
- **新增 `.github/workflows/ci.yml`**：触发条件为 `pull_request: branches: [main]` + `push: branches: [main]`（即只在这两条路径上跑，日常推 `dev_*` 分支不会触发），执行 `mvn --batch-mode --no-transfer-progress clean test`，矩阵 JDK 8 / 17（`fail-fast: false`），`permissions: contents: read`，同 ref 的旧跑次自动取消。刻意只跑到 `test`，不碰 `verify`/`package`——`-Prelease` 之外它们本不该出现在 CI 里，而一旦带 `-Prelease` 就需要签名密钥。两条腿都在本地预先验过绿（JDK 8 用本机 Temurin 1.8.0_422，`source/target 1.8` 下无任何 Java 9+ 语法/API）

### 2.0.0 升级自查清单

- [ ] **全局三个键上提**：`feign.auth.cache` → `feign-auth.cache`、`feign.auth.http` → `feign-auth.http`、`feign.auth.fail-on-no-match` → `feign-auth.fail-on-no-match`
- [ ] **`services` 整体改名**：`feign.services` → `feign-auth.services`，各服务下的 `auth.*` 层级与写法不变
- [ ] **`@FeignClient` 里的占位符同步改名**：`url = "${feign.services.order.base-url}"` → `"${feign-auth.services.order.base-url}"`。这类写法不会编译报错，配置改名后漏改会让 Feign 拿到解析不出的字面量
- [ ] **环境变量 / 配置中心里的同名键**：写法**不变**。Spring 的 `SystemEnvironmentPropertyMapper` 在把属性名映射成环境变量名时会**丢掉短横线**、`.` 换成 `_`，因此改名前后的 `feign.auth.cache.provider` 与新 `feign-auth.cache.provider` 映射到同一个 `FEIGNAUTH_CACHE_PROVIDER`（实测：`FEIGNAUTH_CACHE_PROVIDER` / `FEIGNAUTH_SERVICES_X_BASEURL` / `FEIGNAUTH_HTTP_SOCKETTIMEOUT` 三项在新前缀下都正常绑定）。写有 `FEIGN_AUTH_…`（带下划线分段）的场景改名前后同样都不生效，不必为其调整
- [ ] **使用方自定义 `@Bean FeignAuthProperties` 的代码**：`getAuth()` / `setAuth()` 与 `FeignAuthProperties.GlobalAuth` 已删除，改为 `getCache()` / `getHttp()` / `isFailOnNoMatch()` / `getServices()`。显式 `setCache(null)` / `setHttp(null)` 仍回退默认对象，下游不会 NPE
- [ ] **配了 `cache.provider: redis` 的项目补依赖**：`spring-boot-starter-data-redis` 不再随本 starter 传递引入，需在自身 POM 显式声明（版本由 Spring Boot BOM 管理）。原本就靠它传递拿到 Redis 客户端的项目，升级后会在启动期以「没有 `RedisConnectionFactory`」快速失败，补上依赖即恢复

---

## 1.19.0（已发布，2026-10-16）

相对 1.18.2 的变更汇总（区间 `eba2fb7`…`10f722a`，共 53 个提交）。发布 GitHub Release 时可直接取用本节。

### 破坏性变更

- **`fail-on-no-match` 默认值改为 `true`**：请求未匹配到任何服务时快速失败抛 `FeignAuthConfigurationException`，而非此前的打 WARN 后「不带鉴权头放行」
- **依赖面收窄，使用方需自行引入 OpenFeign**：不再声明 `spring-cloud-starter-openfeign`，同时移除 `spring-cloud-dependencies` / `spring-cloud-alibaba-dependencies` 两个 BOM 的 import；`feign-core` 改为 `optional`（不传递），`spring-boot-starter` 换成 `spring-web`。只加本 starter 就能跑起 Feign 的写法自 1.19.0 起失效；OpenFeign 需由使用方自己的 POM 提供（starter 以 feign-core 10.x 编译）
- **base-url 匹配语义变化**：authority 归一化 + path 作外层前缀 + 段边界前缀匹配，此前因字符串比较偶然 `startsWith` 命中的边缘写法，现在可能落到 fallback 匹配或直接快速失败（详见升级自查清单）
- **数值配置校验提前到启动期，且不再支持「无限等待」**：`feign.auth.http.socket-timeout: 0s`（含负值，会被钳成 0）此前等于无限等待，`max-total: 0` 此前在连接池创建期抛出与配置键无关的 `IllegalArgumentException`；现在连同其余数值边界一起在启动时抛 `FeignAuthConfigurationException` 并点名具体键名与实际值。不足 1 毫秒的正值同样非法（折算毫秒后为 0），该下限在内置 HTTP 客户端构造期还会再校验一次
- **`token-request-headers` 中非 json、非表单的 `Content-Type` 快速失败**：此前静默发出头体错配的请求
- **`method: get` 的客户端凭证改走 `Authorization: Basic`，不再拼进 URL 查询串**：IdP 若只读 query 参数中的 `client_id` / `client_secret`，升级后会收到 400/`invalid_client`。恢复旧行为只需一行 `client-authentication: parameters`（此时按服务记一次 WARN，提示凭据正在 URL 中传输）。`method: post` 的请求体逐字不变，仍按参数发送凭据、也不发 `Authorization` 头

### 新增

- **OAuth2 取号改走内置池化 Apache HttpClient**：不再依赖容器中的 `RestTemplate` Bean，连接池由 `OAuth2TokenRequestClient` 自持（仅依赖 spring-web + httpclient）
- **`feign.auth.http.*` 超时/连接池配置**：`connect-timeout` / `connection-request-timeout` / `socket-timeout`（Duration）、`max-total`（200）、`default-max-per-route`（50）；客户端注册为容器托管 Bean 并实现 `AutoCloseable`，应用关闭时自动释放连接池，无需也不应手动 `new`
- **`token-request-headers` 配置 `application/x-www-form-urlencoded` 时请求体按表单编码发送**（符合 RFC 6749 标准 IdP 写法），默认仍为 JSON
- **默认 Feign `Retryer` 带 `@ConditionalOnMissingBean(Retryer.class)`**：使用方可用自己的 `Retryer` Bean 覆盖（例如 `Retryer.NEVER_RETRY` 关闭自动重放）
- **`feign.auth.cache.provider=redis` 只依赖 `RedisConnectionFactory`**：不再要求容器中存在 `RedisTemplate<Object,Object>` / `StringRedisTemplate`，starter 自建「String 键 + 固定类型 JSON 值」的模板，规避泛型不兼容导致的启动失败与外部序列化器破坏令牌读写
- **`feign.services.<name>.auth.client-authentication`**：选择客户端凭证的发送方式，`auto`（默认：GET 走 RFC 6749 §2.3.1 的 `client_secret_basic`，POST 保持参数形态）| `basic`（一律 Basic 头）| `parameters`（一律参数，即 1.18 及更早的线上形态）。取值不区分大小写，其余取值启动期抛 `FeignAuthConfigurationException` 并点名该键。走 Basic 时只从参数表摘掉凭据两项（字段名与 `request-fields` 同源，改名后同样生效），`grant-type` 等其余参数照常发送；`token-request-headers` 或 `HeaderCustomizer` 已配置 `Authorization` 时以使用方为准、starter 不代发凭据
- **启动期配置校验**：`FeignAuthProperties` 实现 `InitializingBean`（该基线上 `@Validated`/`@DurationMin` 无效——依赖树内没有 javax.validation，且 `@DurationMin` 自 Boot 2.4 才存在）。校验项：三个超时折算毫秒后必须大于 0、两个连接池上限必须大于 0、`cache.redis.key-prefix` 不得为 null、`cache.provider` 只能是 `local` 或 `redis`（不区分大小写）；每个服务的 `expire-ahead-seconds` 不得为负、`token-expires-in-seconds` 必须大于 0、`expired-token-statuses` 按 `response-status-field` 分档校验（见修复节）、`client-authentication` 只能是 `auto` / `basic` / `parameters`（不区分大小写）。违规即抛 `FeignAuthConfigurationException`，信息直接给出配置键与实际值；因为是 Bean 生命周期校验，使用方自定义 `@Bean FeignAuthProperties` 的装配方式同样生效

### 变更

- **Redis 令牌缓存条目格式变化**：键由 JDK 序列化改为纯 String（形如 `feign-auth:token:{service}:{client}`），值改为只含 `accessToken` / `ttl` / `expireAt` 三字段的固定类型 JSON（不写 `@class` 等类型元数据）。升级后 JDK 序列化的旧格式条目无法读取，会 WARN 删除并在下次取号时按新格式重建——仅一次性缓存失效，无业务影响，无需手动清缓存
- **过期令牌重放的前提由「一定重放」改为「本次真正驱逐到令牌才重放」**：`TokenFetcher.invalidateToken` 返回 `false` 现在意味着「30 秒冷却期内被抑制」或「缓存本无令牌」，两者都不再重放业务请求（详见修复节）
- **鉴权头注入日志由 `INFO` 降为 `DEBUG`**：`FeignAuth [oauth2] service=… header=… path=…` 这类每请求一条的日志不再默认刷屏
- **热路径 WARN 按原因去重，同一原因只提醒一次**：`fail-on-no-match: false` 时「未匹配到服务」的 WARN 按 baseUrl 去重、请求 URL 无法解析时的 WARN 按该 URL 去重，后续同一 key 降级为 `DEBUG`（去重键上限 32 个，超限后不再记录新键）。此前同一个配置笔误会让每个请求都打一条 WARN，把业务日志刷满
- **每请求的服务匹配降为单趟、近乎零分配**：`ServiceMatcher.match` 每个请求都要跑一次，此前会为它分配候选列表、前缀命中列表、fallback 列表各一个 `ArrayList` 并做一次排序，且每个服务的 `base-url` 都重新解析两遍（authority 与路径段）。现在单趟完成匹配、非法配置信息按需拼接，`scheme://host:port` 与配置路径段的解析结果按 URL 串记忆化（两个缓存各上限 256 条，超限后不再记录新键）。**匹配优先级、异常类型与文案逐字不变**。同一测法（16 个服务、8 个命中同一 authority）实测单次调用 **9.6 µs / 14.4 KB → 0.77 µs / 0.69 KB**
- **注入鉴权头前先清空同名 header**：`RequestTemplate.header()` 是追加语义，而 Feign 重试会在同一个 template 上重复执行拦截器，此前会导致鉴权头重复累积
- **令牌请求体改用容器注入的 `ObjectMapper` 序列化**：此前客户端自建 `ObjectMapper`，现在与响应解析共用同一个（使用方对容器的 Jackson 定制会同时作用于请求体）
- **配置类样板代码由 Lombok 生成**（`@Getter`/`@Setter` 等，`provided` 作用域）：不引入运行时依赖，getter/setter 语义不变
- **代码注释与 Javadoc 统一译为中文**（不影响行为与公共签名）

### 修复

#### 服务与路径匹配

- **P1：`@FeignClient(url = "${feign.services.x.base-url}")` 且 base-url 带路径时每个请求抛异常**——现按 `scheme://host:默认端口` 归一化匹配，配置的 path 自动作为外层前缀参与路径匹配，无需再把路径挪进 `path-prefixes`
- **P1：`auth.type` 拼写错误（`oauth`、`apikey`）或 `auth` 缺失时静默放行未鉴权请求**——现始终快速失败，不受 `fail-on-no-match` 影响
- **前缀匹配未校验段边界**：`/api/order` 可误匹配 `/api/orders` 类需求——改为段边界匹配
- **无匹配异常的报错信息**现包含已配置服务清单与修复指引，可据此定位 target URL 与配置不一致的根因
- **两侧请求路径推导口径统一（连续斜杠导致的「不驱逐、不重放」）**：拦截器用「Feign target 前缀 + 方法路径」拼请求路径，401/421/423 处理侧用最终 URL 反推路径。Feign 自身的拼接规则（`RequestTemplate.target()` 只去掉一个末尾 `/`，`normalizePath` 不折叠 `//`）让两侧在 `base-url: https://api.x.com/api//`、`{}` 变量展开出多余斜杠这类非规范写法下得到两个不同字符串，后果是「鉴权头按 A Client 注入、驱逐时却按另一个 Client 的缓存键去找」——`invalidateToken` 返回 `false`，401 从「驱逐并重放」变成不可重试的 `FeignAuthTokenException`。现新增 `PathUtils.normalizeRequestPath`（补 `/` 开头、去查询串与 `#` 片段、折叠连续 `/`、去末尾 `/`，根路径 `/` 例外保留），两侧都经过它；`normalizePath`（`@since 1.0.0`）语义不变：`bestPrefixMatchLength` 仍用它处理**配置的** `path-prefixes`（所以把前缀写成 `/api//measure` 依然匹配不上），而 `baseUrlPath`（配置 `base-url` 里那段作为外层前缀的路径）与 `OAuth2ClientMatcher`（Client 级 `path-prefixes` 匹配）已一并改为 `normalizeRequestPath`——否则 `base-url: https://api.x.com/api//v1` 时配置侧剥不掉已折叠的请求路径，那一截路径前缀会静默失效；直接调用 `TokenFetcher.getToken(service, "/api//x")` 的集成方也会与上述两侧口径不一致
- **最终请求 URL 无法被 `URI.create` 解析时**（如使用方手工构造 `Request`、绕过了 Feign 对字面量的百分号编码，路径含未编码空格）错误解码器不再把 `IllegalArgumentException` 抛进业务代码：现记 WARN 后按「未匹配服务」分支处置，仍抛 `FeignAuthTokenException`，只是不做令牌驱逐与重放

#### 令牌请求客户端

- **`token-url` 写法非法时不再抛不含配置键的裸异常**：POST 分支此前把原始字符串交给 `new HttpPost(String)`，缺协议名（如 `127.0.0.1:8080/oauth/token`）时抛的是 `URI.create` 的 `IllegalArgumentException: Illegal character in scheme name at index 0`——消息里没有 `token-url`、也看不出问题出在哪个配置项（GET 分支走 `URIBuilder` 已有 `Invalid token-url` 报错，两分支口径不一致）。现两分支共用 `parseTokenUrl`，统一在请求期抛 `FeignAuthConfigurationException: Invalid token-url: <原值>`
- **接住 `ContentType.parse` 的两种失败**：配置了无法解析的 `token-request-headers.Content-Type`（如 `;`、`,`、`;;`、纯空白分隔符）时不再抛裸 `org.apache.http.ParseException`——`IllegalArgumentException`（未知 charset）此前已接，`ParseException` 作为 `RuntimeException` 漏接。现统一转成 README 承诺的 `FeignAuthConfigurationException`，信息点名具体配置值
- **取号响应体新增 64 KiB 硬编码读取上限**，且只按实际读到的字节累积、不再依据响应声明的 `Content-Length` 预分配缓冲。此前 `EntityUtils.toString` 会按对方声明的长度分配 `CharArrayBuffer`（约 2 倍字节数的堆），超大错误页或伪造的 `Content-Length` 一次即可吃掉数百 MB~2 GB 堆并拖垮持锁的取号路径；声明长度超过 `Integer.MAX_VALUE` 时抛出的还是 `IllegalArgumentException`，同样绕过 `execute()` 的 `IOException` 兜底。处置：非 2xx 截断后照常交给解析器（异常信息给出正文头部片段），2xx 却超限的直接抛 `FeignAuthTokenException`
- **读取响应正文不再假设 `HttpEntity.getContent()` 非 null**：本版把 `EntityUtils.toString` 换成自己读流时丢掉了它对 null 内容流的容忍（`EntityUtils.toString` 首句即 `if (inStream == null) return null;`），于是 `getContent()` 返回 null 会在 `in.read(...)` 处抛 NPE；该 NPE 是 RuntimeException，会绕过 `execute()` 只兜 `IOException` 的转换，最终被锁包装器改写成「Error executing with lock for key」。现在 null 内容流与「无 entity」同样按空正文处理，交给解析器得到与 1.18.2 一致的报错
- **令牌端点返回非 2xx 时异常信息不再只有状态码**：现按 RFC 6749 错误响应提取 `error` 与 `error_description` 一并抛出；响应体不是 JSON（如网关 HTML 错误页）时附带原文，两者均截断至 512 字符上限，避免超长错误页灌进日志
- **显式关闭 Apache HttpClient 的两项默认自动行为**：`disableAutomaticRetries()`（幂等 GET 遇连接中断不再被静默重试，令牌端点最多被访问一次）与 `disableRedirectHandling()`（`method: get` 时 IdP 返回 3xx 不再被跟随，`Authorization` 中的 client 凭证不会随重定向送出）。`method: post` 行为不变——POST 本就不被自动重试、也不被跟随重定向
- **令牌响应按响应声明的字符集解码，未声明才回退 UTF-8**：此前无条件按 UTF-8 读取正文，声明 `charset=GBK` 之类的 IdP 响应会解出乱码，令牌字段解析随之失败或读出错值
- **未知响应字符集按 UTF-8 兜底**：令牌响应声明了 JVM 不认识的 charset（如 `charset=UTF-9`）时不再抛 `UnsupportedCharsetException`——解析由 `ContentType.get()` 改为 `getLenient()`。旧行为下该异常是 RuntimeException，绕过 `execute()` 只兜 `IOException` 的转换，一路逃到锁实现被改写成「Error executing with lock for key」，真实原因只剩在 cause 里；使用方自定义 `LockProvider` 时更是直接拿到裸异常
- **构造期拒绝非法超时，不再静默钳成「无限等待」**：`toMillis` 此前用 `Math.max(millis, 0)`，负值（以及绕过启动期校验的自定义路径）会变成 RequestConfig 的 0 = 无限等待。现在超时为 null、0、负值或不足 1 毫秒（四舍五入后同样是 0）都在构造期抛 `FeignAuthConfigurationException` 并点名 `feign.auth.http.connect-timeout` / `connection-request-timeout` / `socket-timeout`。YAML 路径已由启动期校验覆盖，本条补齐使用方自行 `new OAuth2TokenRequestClient(...)` / 声明自定义 Bean 时传入手搓 `FeignAuthProperties.Http` 的缺口
- **启动期与构造期的超时下限口径统一为「折算毫秒后必须大于 0」**：此前 `FeignAuthProperties` 只判 `Duration.isZero()/isNegative()`，客户端判 `toMillis() <= 0`，于是 `socket-timeout: 500us` 这类不足 1 毫秒的正值能过启动校验；又因为使用方自定义 `TokenFetcher` Bean 时 `@ConditionalOnMissingBean(TokenFetcher.class)` 会让整组内嵌配置让位、客户端 Bean 根本不再创建，这类值在自定义装配下彻底无人校验。现在两处都拒绝，报错文案一致
- **超长超时不再先抛 `ArithmeticException`**：两处判定都从 `toMillis() <= 0` 改为与 `Duration.ofMillis(1)` 做 `compareTo`。`toMillis()` 内部是 `multiplyExact`，`P300000000000D` 这类超大时长会先溢出成 `ArithmeticException`——消息里没有配置键，也不是「invalid configuration」的口径。构造期一侧同时把上限判定改为 `compareTo`，超过 `Integer.MAX_VALUE` 毫秒仍按既有约定截断，不再依赖会溢出的 `Math.min(toMillis(), …)`
- **`expire-ahead` 配置过大时保证生效 TTL 不小于 1 秒**：提前刷新量超过 `expires_in` 时此前算出非正 TTL，Redis `SETEX` 直接拒绝、本地缓存则立即过期，表现为每次请求都打令牌端点的「取号风暴」；现把 `expire-ahead` 钳制到 `expires_in - 1` 以内，并在缓存写入侧对 TTL 兜底 1 秒
- **`expires_in` 巨值导致 expireAt 溢出为负、每请求刷新**：生效 TTL 统一钳制为上限 1 天（86400 秒），覆盖「毫秒误标为秒」这类 IdP 错误

#### 令牌缓存与分布式锁

- **本地锁的空闲清理竞态**：改为 64 条带 `ReentrantLock`，原 `inUse` 计数清理路径一并删除
- **`RedisLockProvider` 解锁异常不再吞掉/掩盖业务异常**
- **Redis 中类型异常的缓存值** WARN 后删除，不再让坏键长期阻断读写
- **`RedisTokenStore.remove` 不再直接拆箱模板返回值**：改为与 `RedisLockProvider` 同一写法 `Boolean.TRUE.equals(...)`（null 视作「未删除」）。仅在**使用方通过 `RedisTokenStore(RedisTemplate, Redis)` 注入自建模板并覆写 `delete` 返回 null** 时才可能触发，届时 NPE 会打断过期令牌驱逐链路（`FeignAuthStatusHandler → invalidateToken → remove`），把「淘汰并重试」变成裸异常。spring-data-redis 2.2.5 与 2.7.18 的自带实现都会把入队无结果的情况返回 `false`（源码即 `result != null && result.intValue() == 1`），因此正常路径行为不变，本条属风格统一的兜底
- **过期令牌驱逐的 30 秒冷却只在真正驱逐到令牌时起算**：`invalidateToken` 此前**先写冷却时间戳、后调用 `tokenStore.remove`**，于是一次什么都没删成的空转（缓存里的令牌已按自身 TTL 过期，`remove` 返回 `false`）或 `remove` 抛异常（如 Redis 故障）同样会起算 30 秒冷却：这段时间内即使缓存里已有一个新令牌、也确实需要淘汰，仍会被判「冷却中」而跳过，请求侧表现为持续收到不可重试异常，而 WARN 说的是 `eviction suppressed within cooldown`，真实原因其实是「缓存本无令牌」。现改为**仅在 `remove` 返回 `true` 时**写入时间戳；反风暴语义不变（同一键被真正淘汰后 30 秒内不再驱逐/重放；并发第二次驱逐面对空缓存本就返回 `false`）
- **驱逐令牌时的存储异常统一转成 `FeignAuthTokenException`**：`invalidateToken` 调用 `tokenStore.remove` 处此前没有类型转换，Redis 连接失败等 spring-data 的 `RuntimeException` 会原样穿过 `FeignAuthStatusHandler` 抛给业务方，调用方按本 starter 声明的异常类型做统一降级时接不住。现由私有 `removeCachedToken` 接住 `RuntimeException` 再包装，信息点名 service 与 clientId，`cause` 完整保留（真实原因仍可读）。冷却语义不变：抛出时不写冷却时间戳，下一次驱逐机会不受影响。starter 自己声明的两类异常（`FeignAuthTokenException`、`FeignAuthConfigurationException`）一律原样透传，不再被二次包装——与 `RedisLockProvider` 的处理口径一致

#### 自动配置与装配

- **`feign.auth.cache.provider=redis` 而容器内没有 `RedisConnectionFactory` 时，启动报错点名根因**：`RedisTokenStore` / `RedisLockProvider` 都以 `@ConditionalOnBean(RedisConnectionFactory.class)` 为前提，连接工厂缺失（依赖被排除、`RedisAutoConfiguration` 被 exclude 等）时两者一律不注册，`TokenFetcher` 于是抛出 `NoSuchBeanDefinitionException: No qualifying bean of type 'TokenStore'`——只说明「参数注入不上」，与根因无关，使用方无从下手。现在 `tokenFetcher` 工厂方法改用 `ObjectProvider<TokenStore>` / `ObjectProvider<LockProvider>` 取Bean，取不到即抛 `FeignAuthConfigurationException`，信息给出键名、缺失的 `RedisConnectionFactory` 与两种修法（补 Redis 配置或改回 `local`）。这条判断只可能出现在 starter 自己的 `TokenFetcher` 装配路径上：使用方自备 `TokenStore`/`LockProvider` 时不受影响，自备 `TokenFetcher` 时 starter 的整组缓存装配让位、也不会被误判（早期实现把判断放在外层的占位 Bean 上，那种场景下即使没有任何组件消费缓存也会启动失败）
- **自定义 `@Bean FeignAuthProperties` 显式置空不再导致 NPE**：使用方以 `setAuth(null)`（或 `getAuth().setCache(null)` / `setHttp(null)` / `getCache().setRedis(null)`）方式装配时，下游 `getAuth()` 链路此前抛 NPE；现在这些 setter 统一把 null 回退为默认对象，配置树恒可读取。注意**单个服务**的 `auth` 仍保持快速失败语义，不做回退

#### 配置校验

- **`expired-token-statuses` 的启动校验按 `response-status-field` 分档**：同一个列表有两个消费位置——既与 HTTP 响应状态码比较，也在配置了 `response-status-field` 时与响应体该字段的值比较（README「过期令牌的识别」承诺「值命中 expired-token-statuses 同样触发」），而 `{"code":10001}`、`-1` 这类不规范业务码是既有用法的常态。本版开发过程中一度无条件限制 100~599，会让这些既有配置在升级后直接启动失败。现改为：**未配置** `response-status-field` 时仍按 100~599 校验（此时列表只会与 HTTP 码比较，范围外必然是 `4010` 这类笔误，异常信息同时提示业务码需配合 `response-status-field`）；**已配置**时一律放行，仅禁止 null 元素。IDE 元数据描述与 README 同步说明「既匹配 HTTP 状态码，也可匹配响应体业务码」
- **`cache.provider` 的取值本身也纳入启动校验**：写成 `rediss` 这类笔误时，`local` 与 `redis` 两组 Bean 的 `@ConditionalOnProperty` 条件都不成立，快速失败的消息会把人指向「补一个 Redis 连接」这条完全无关的方向。现按实际值直接拦下（`must be either 'local' or 'redis'`）。大小写不敏感是与 Spring 的 `havingValue` 比较口径对齐的——实测 `provider: REDIS` 本来就能正常装配，若校验区分大小写反而会拒掉可用的配置

#### 安全

- **非 HTTPS 的 `token-url` 现在会提醒一次**：明文 `http://` 端点让 `client_secret` 与返回的 access token 都明文过网。首次取号时按 authority（`scheme://host:port`）记一条 WARN，回环地址（`localhost` / `127.*` / `::1`）视为本地开发用法不提示；仍不拦阻请求，也不校验证书
- **显式 `client-authentication: parameters` 配 `method: get` 时按服务记一次 WARN**：该组合把凭据放回查询串（代理、网关与 IdP 访问日志会留痕），提示一次以便定位配置来源；默认的 `auto` 下 GET 已改走 Basic，不会触发
- **Redis 令牌条目的值序列化不再使用带 default typing 的 `GenericJackson2JsonRedisSerializer`**：此前 JSON 里的 `@class` 决定应用实例化哪个类，一旦 Redis 可被第三方写入（共享实例、弱口令、被 SSRF 触及、与其他业务共库），即可用载荷触发反序列化攻击（classpath 上有可用 gadget 时为 RCE 级）。现改为固定类型序列化器：只按 `OAuth2AccessToken` 读写、不写类型元数据、读时仅忽略遗留的 `@class` 字段（其他业务的 JSON 对象会因未知字段报错并被 WARN 删除，不会被读成空令牌）。使用方通过 `RedisTokenStore(RedisTemplate, Redis)` 传入自建模板的路径不受影响，仍按自己的序列化器工作
- **`OAuth2AccessToken.toString()` 不再包含令牌值**，防止令牌经日志或异常拼接泄露

#### 文档与 IDE 配置元数据

- README 特性列表中「本地锁（synchronized）」更正为分段 ReentrantLock（与锁实现章节一致）；`key-prefix` 默认值更正为 `feign-auth:`；「环境要求」按实测重写（Boot 2.2.x~2.7.x 兼容口径、OpenFeign 需自行引入）；补 `许可证` 章节（LICENSE 文件与 POM `<licenses>` 早已存在，缺的只是 README）
- `expired-token-statuses` 元数据补 `defaultValue: [401, 421, 423]`（此前只有描述文字提到默认值，IDE 悬浮无提示），并新增 `fail-on-no-match` 的元数据条目
- **README「令牌请求 HTTP 客户端」一节的粗体小标题**「取号请求不会被客户端自动追加」改为「取号请求不会被客户端层自动重试/重定向」：该段正文讲的是 `disableAutomaticRetries()` 与 `disableRedirectHandling()`，原标题的「追加」语义不通
- `response-status-field` 的说明修正为「仅对非 2xx 响应生效」（该检测挂在 Feign 的 `ErrorDecoder` 上，2xx 永远不会触发），元数据描述补充完整触发条件（非 2xx + HTTP 状态码本身未命中 + 服务为 oauth2），README 新增「过期令牌的识别」小节说明两条触发路径
- README 补「重试与请求重放」一节（默认 `Retryer` 的行为、重放有副作用的请求如何用自己的 `Retryer` Bean 关掉）、「令牌请求不自动重试/不跟随重定向」与 Redis 条目 JSON 格式说明（含排障 `GET` 方式、值内含令牌明文需按敏感数据管控）
- README「完整示例配置」中三个 client 的 `grant-type` 示例值由 `credentials` 改为 `client_credentials`（RFC 6749 取值；旧写法读起来像推荐值，实际会被原样发给 IdP）
- **README 新增「客户端认证方式（client-authentication）」一节**：三种取值与各自的线上形态、`auto` 为什么保留 POST 参数形态（多数派 + 老 IdP 只认请求体）、Basic 下的三点口径（只摘凭据两字段且跟随 `request-fields` 改名、已配置 `Authorization` 时不代发、`client_id` 含冒号时的报错与修法），并给出 GET 改前/改后的请求行对照
- **README 新增「凭据与传输安全」一节**：说明 `method: get` 默认已把凭据挪进 `Authorization` 头（此前实测 IdP 侧收到 `GET /oauth/token?grant_type=…&client_secret=<明文密钥>&client_id=…`，URL 会被 IdP/网关访问日志、APM、HttpClient 的 wire/headers DEBUG 日志留痕），显式 `client-authentication: parameters` 才会回到查询串并伴随一次 WARN；`token-url` 应使用 HTTPS，明文 `http://` 下密钥与令牌都明文过网，现在 starter 会按 authority 提醒一次（回环地址除外）但不拦阻。附「已知边界」：`token-url` 缺协议名时请求期抛 `FeignAuthConfigurationException: Invalid token-url: <原值>`（GET/POST 同口径），非 HTTP(S) 协议时仍抛 `Token request failed: null`
- **IDE 元数据同步**：新增 `feign.services.*.auth.client-authentication` 条目（`defaultValue: auto` + 三个取值的下拉说明），`method` 与 `token-url` 的描述补上新默认行为与 HTTPS 提示

### 1.19.0 升级自查清单

- [ ] **确认 OpenFeign 由你自己的 POM 提供**：本 starter 不再传递引入 `spring-cloud-starter-openfeign`（`feign-core` 为 optional），升级后若原先只依赖本 starter 拿到 Feign，需要自行补上该依赖
- [ ] **base-url 带路径的写法恢复正常**：`base-url: https://api.x.com/v1` 此前每个请求抛异常；现按 `scheme://host:默认端口` 归一化匹配，配置的 `/v1` 自动作为外层前缀参与路径匹配，**无需**再把路径挪进 `path-prefixes`
- [ ] **显式默认端口等价**：`https://api.x.com` 与 `https://api.x.com:443`、`http://host` 与 `http://host:80` 视为同一服务；非默认端口（如 `:8080`）仍严格区分
- [ ] **段边界匹配收紧**：`path-prefixes: /api/order` 不再命中 `/api/orders`；此前靠偶然 `startsWith` 生效的配置需要显式补全前缀
- [ ] **auth.type 拼错不再静默放行**：`oauth`、`apikey` 等错误取值（或整个 `auth` 缺失）此前只打 WARN 后不带鉴权头发出请求，现在直接抛 `FeignAuthConfigurationException`；确有「故意不鉴权」的服务时，请勿为其配置 `base-url` 匹配，或全局设 `feign.auth.fail-on-no-match: false`（不推荐）
- [ ] **连续斜杠不再影响匹配**：路径里的 `//`（`base-url` 笔误、`{}` 变量展开出的多余斜杠）现在在鉴权头注入、过期令牌驱逐、Client 前缀匹配以及配置 `base-url` 的路径段这几处都折叠成单个 `/` 并去末尾斜杠（根路径 `/` 保留），同一请求始终命中同一个服务与 Client；`base-url` 中间带 `//` 时配置的那截路径前缀此前会静默剥不掉。**配置里的 `path-prefixes` 本身仍不折叠 `//`**（写成 `/api//measure` 匹配不上）
- [ ] **生效 TTL 上限 1 天**：超长 `expires_in`（含毫秒误标）一律按 86400 秒缓存，每日刷新
- [ ] **持续 401 不再无限重试刷令牌**：同一 `{service}:{client}` 的令牌淘汰有 30 秒冷却（硬编码，按缓存键），冷却期内命中过期令牌状态码直接抛不可重试的 `FeignAuthTokenException` 而非重放请求；确实需要每次都重试的场景请通过自定义 `Retryer` / `ErrorDecoder` 接管
- [ ] **令牌请求不再被客户端层自动重试/重定向**：`token.method: get` 时连接中断现在直接失败（此前 HttpClient 默认自动重试一次），IdP 返回 3xx 现在抛异常且不再跟随（此前 `Authorization` 中的 client 凭证会随重定向送出）。`token.method: post` 行为不变
- [ ] **取号响应体上限 64 KiB**：若 IdP 返回超过 64 KiB 的 2xx 令牌响应（携带大量自定义 claim 的极端 JWT 等），现在直接失败并报 `Token response exceeds 65536 bytes`
- [ ] **令牌请求 Content-Type 决定请求体编码**：`token-request-headers` 配 `application/x-www-form-urlencoded` 改发表单编码请求体（符合 RFC 6749）；其他非 json 类型现在快速失败，而不再静默发出「头体错配」请求
- [ ] **Redis 令牌条目不再写类型元数据**：升级无需清缓存，1.18.x 的 JDK 序列化旧条目会被 WARN 删除并在下次取号时按新格式重建；本版本之内（早期带 `@class` 的格式）写入的条目仍可正常读出。Redis 与其他业务共享、写入不受控的场景，外部载荷自此不会再驱动应用实例化任意类
- [ ] **超时与连接池数值必须是正数**：`feign.auth.http.{connect-timeout,socket-timeout,connection-request-timeout}` 必须是正 Duration（`0s`、负值、`500us` 这类不足 1 毫秒的正值现在启动即失败——折算毫秒后都是 0，此前 `0s` 等于无限等待），`max-total` 与 `default-max-per-route` 必须大于 0；每个服务的 `expire-ahead-seconds` 不得为负、`token-expires-in-seconds` 必须大于 0；`expired-token-statuses` 在**未配置** `response-status-field` 时必须是 100~599 的 HTTP 状态码，配置了该字段后同一列表还要与响应体字段值比较，`10001`、`-1` 这类业务码合法、不受区间限制；两种情况下 null 元素都非法
- [ ] **`method: get` 的凭据改走 `Authorization: Basic`**：IdP 若只认查询串里的 `client_id` / `client_secret`，升级后会拒绝取号；此时加一行 `feign.services.<name>.auth.client-authentication: parameters` 即退回 1.18 的参数形态（会按服务记一次 WARN）。`method: post`（默认）的请求体不受影响
- [ ] **`token-url` 用 HTTPS**：明文 `http://` 端点现在首次取号会按 authority 记一条 WARN（回环地址不提示），但仍不校验协议、也不拦阻请求。客户端凭证一旦泄露等价于该 Client 的全部权限，升级时请顺手核对现网配置
- [ ] **`feign.auth.cache.provider` 只能是 `local` / `redis`**：拼错（`rediss`）或配成空值现在启动即失败并给出实际值；取值不区分大小写（`REDIS` 与既有行为一样能装配）。provider=redis 而容器中没有 `RedisConnectionFactory` 时同样启动失败并点名该键与修法（此前是一句看不出根因的 `NoSuchBeanDefinitionException`）；使用方自备 `TokenFetcher` 时这两条校验都不参与

### 公共 API 破坏性变更（内部类，普通用户不涉及）

以下类被视为 starter 内部实现，1.19.0 相对 1.18.x 的构造器/方法签名有破坏性变化；仅当你曾直接构造或继承它们时需要修改：

- [ ] `OAuth2TokenRequestClient` 构造器由 `(RestTemplate, OAuth2TokenResponseParser, HeaderManager)` 改为 `(OAuth2TokenResponseParser, HeaderManager, ObjectMapper, FeignAuthProperties.Http)`；类现实现 `AutoCloseable`，且已注册为容器托管 Bean（应用关闭时自动释放连接池），无需也不应再手动 `new`
- [ ] `OAuth2TokenResponseParser.parse` 首参由 `ResponseEntity<String>` 改为 `(int statusCode, String body)`
- [ ] `RedisTokenStore` 构造器由 `(RedisTemplate<Object,Object>, Redis)` 改为 `(RedisConnectionFactory, Redis)`（另有 `(RedisTemplate<String,Object>, Redis)` 重载用于自定义模板）；`OAuth2AccessToken.isExpired()` 标注 `@JsonIgnore`

## 1.18.2（已发布，2026-06-17，tag `35c6677`）

相对 1.18.1 的变更汇总（区间 `2545fc3`…`35c6677`，共 2 个提交）。这是一次纯字符串工具类替换的重构版本：没有新增配置项，没有新增能力，也没有修复用户可见的缺陷。发布 GitHub Release 时可直接取用本节。

### 变更

- **主源码的字符串判空统一改用 Apache Commons Lang3**：`org.springframework.util.StringUtils` 换成 `org.apache.commons.lang3.StringUtils`，涉及 9 个主源码类（`FeignAuthProperties`、`FeignAuthRequestInterceptor`、`FeignAuthStatusHandler`、`HeaderManager`、`OAuth2TokenRequestClient`、`OAuth2TokenResponseParser`、`TokenFetcher`、`AuthType`、`PathUtils`）。`hasText(x)` → `isNotBlank(x)`／`isBlank(x)`、`trimWhitespace(x)` → `strip(x)`，两组方法都以 `Character.isWhitespace` 判定且 null 安全，语义逐项对应；`AuthType.from` 里此前以全限定名内联书写的 Spring 调用一并改为 import lang3
- **删除两处重复的手写 `trimTrailingSlash` 循环**：`PathUtils.isSameBaseUrl` 与 `FeignAuthRequestInterceptor` 各自实现的「剥掉末尾全部 `/`」改为 `StringUtils.stripEnd(value, "/")`，与旧循环逐字符等价（`"/"` 仍归一为 `""`）
- **一处口径值得记录（null 与空白不再同等对待）**：`token-prefix`、`request-fields.client-id`、`request-fields.client-secret`、`client.grant-type` 这四个「回退默认值」的位置由 `hasText(v) ? v : 默认` 改为 `StringUtils.defaultString(v, 默认)`。后者只在值为 **null** 时回退，配成空串或纯空格时会被原样使用：`token-prefix: " "` 会把空格当前缀拼进请求头，`client-id: ""` 会以空参数名取号，`grant-type: ""` 会发出空值 `grant_type`。**这些键整行省略（保持 null）时行为与 1.18.1 完全相同**；`header-name` 与 `token-header` 用的是 `defaultIfBlank`，不受影响
- **`ServiceMatcher` 仍留有一处 Spring 工具类调用**：`match()` 里的 `org.springframework.util.StringUtils.hasText(requestPath)` 本次没有换掉，「降低对 Spring 工具类的耦合」到 1.18.2 尚未完全收口（后续版本已改为 lang3）

### 新增

- **POM 显式声明 `org.apache.commons:commons-lang3`**：不写版本号，由 `spring-boot-dependencies` BOM 管理（Boot 2.2.5 下解析为 3.9，compile 作用域）。此前该坐标不在本 starter 的类路径上（`spring-boot-starter`、`spring-cloud-starter-openfeign`、`httpclient`、`spring-boot-starter-data-redis` 均不传递它），**自 1.18.2 起它成为使用方的一个新增传递依赖**；构建侧若有依赖白名单或 maven-enforcer 规则，需要登记该坐标

### 文档与测试

- `PathUtils` 补齐 Javadoc：类级概述与用法示例，`normalizePath`、`isSameBaseUrl`、`bestPrefixMatchLength` 各带输入→输出对照，`List` 重载补 `@see #bestPrefixMatchLength(Iterable, String)`（该重载在 1.18.1 已存在，只是转调 `Iterable` 版本的冗余签名，无行为变化）
- README 安装片段版本号 1.18.1 → 1.18.2
- `FeignClientConfigTest` 删除未被调用的私有辅助方法 `templateFor`（提交 `2545fc3`），不影响生产代码

### 1.18.2 升级自查清单

- [ ] **配置无需改动**：没有新增、删除或改名的配置键，`@ConfigurationProperties` 结构与公共 API 相比 1.18.1 完全不变
- [ ] **类路径多一个 `commons-lang3`**（3.9，compile）：配了依赖白名单／enforcer 规则或使用内网镜像仓库的，需要提前登记与同步
- [ ] **不要用空串触发默认值**：若曾把 `token-prefix`、`request-fields.client-id`、`request-fields.client-secret`、`client.grant-type` 配成空串或纯空格以走默认值，本版本起该默认值不再生效（见「变更」第三条）；正确写法是整行省略

## 1.18.1（已发布，2026-06-17，tag `a9c0099`）

相对 1.18.0 的变更汇总（区间只有 1 个提交 `a9c0099`，2026-06-17 11:21 +0800；与 1.18.2 同日发布，1.18.2 只是把字符串工具类换成 Commons Lang3）。本版是并发锁与重试时序的修复版本，无新增配置项。发布 GitHub Release 时可直接取用本节。

### 修复

- **Redis 解锁改为 Lua 脚本原子执行**：原先是 `RedisCallback` 里先 `GET` 比对持有者、再 `DEL`，两次命令之间不原子——锁在 `GET` 之后、`DEL` 之前过期并被另一个线程抢到，那次 `DEL` 删掉的就是**别人的锁**，被删者随后又会误删第三个持有者的锁，形成级联串扰。现改为单条 `if redis.call('get',KEYS[1])==ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end`，比较与删除在同一次求值里完成
- **只有真正拿到锁才执行解锁**：`execute` 里的自旋失败（`Failed to acquire lock for key`）和业务异常此前仍会走 `finally` 里的无条件 `unlock`
- **本地锁不再清理正在被占用的锁**：`cleanupExpiredLocks` 此前只按「进入临界区时写入的 timestamp 超过 60 秒」删除表项，一个仍在执行的慢请求（IdP 取号卡住）会被连锁对象一起从 `ConcurrentHashMap` 摘掉，下一个请求 `computeIfAbsent` 新建出**另一把锁**，两个线程于是并行取同一个 client 的令牌。现给锁对象加 `volatile boolean inUse`（进 `synchronized` 时置位、`finally` 复位），清理时跳过占用中的项

### 变更

- **过期令牌重放前的等待从约 100 毫秒变为 1 秒**：`handleExpiredToken` 抛出的 `RetryableException` 此前 `retryAfter` 传 `null`，Feign 的 `Retryer.Default` 于是按 `period × 1.5^(attempt-1)` 退避（starter 默认 `Default(100, 1s, 2)`，首次重试约 100ms）；现在带上「当前时间 + 1 秒」，`Retryer.Default` 会读取 `retryAfter` 并睡眠到该时刻（受 `maxPeriod = 1s` 封顶），效果就是每次驱逐后重放前先等满 1 秒，避免令牌刚被驱逐就立刻并发打回 IdP。**使用方自定义 `Retryer` 时按各自实现对 `retryAfter` 的处理而定**（`Retryer.NEVER_RETRY` 仍直接抛出、不等待）
- **Redis 锁自旋预算收窄**：重试间隔 100ms → 200ms、最大重试次数 300 → 60，即锁竞争的容忍时长由约 30 秒降到约 12 秒；等不到锁的请求会更早失败。两个数值仍是硬编码常量，未开放配置
- **`auth.type` 既不是 `api_key` 也不是 `oauth2` 时补了一条 WARN**：`apply()` 的两个独立 `if` 改为 `if / else if / else`，落到 else 分支时打 `has unsupported auth type ... request will be sent without auth header` 后照常发出无鉴权头的请求（此前是静默发出）。**注意：1.19.0 起这条 WARN 路径改为直接抛 `FeignAuthConfigurationException`**
- **`TokenFetcher` 构造器补了两条断言**：`tokenStore`、`lockProvider` 为 null 时在装配期即失败，不再等到首次取号抛 NPE
- **README 同步**：安装片段版本号，本地锁清理策略改为「超过 60 秒**且未被占用**」，Redis 锁参数小节按新的内置默认值改写并补上「Lua 原子解锁」「未获取到锁不解锁」两条

### 行为权衡与已知边界

- **未获取到锁就不解锁的代价**：如果 `SET` 已经写进 Redis、但响应因连接中断而失败，`tryLock` 返回 false → `locked` 保持 false → 那把自己的 requestId 留在键上的锁不会被主动清掉，要等 30 秒 TTL 自然过期，期间该缓存键的取号会持续自旋失败。相对「误删他人锁」的正确性问题，这一取舍是有意的
- **本地锁仍留有一个窗口**：`inUse` 是在进入 `synchronized` **之后**才置位的，所以「`computeIfAbsent` 已拿到锁对象、尚未进入 `synchronized`」这段时间里表项仍可能被清理掉。本次只堵住了最严重的「删掉正在使用的锁」。**该实现在 1.19.0 被整体换成 64 条带 `ReentrantLock`，不再有清理逻辑，这个窗口连同它所在的整个 `inUse` 机制一起被删除**

### 说明（对使用方无可观察差异）

- `FeignClientConfig` 的构造参数由 `TokenFetcher` 改为 `ObjectProvider<TokenFetcher>`，同时去掉了对它的 `Assert.notNull`。但注入点用的仍是 `getIfAvailable()`（构造当时即解析，并非惰性），且容器中没有 `TokenFetcher` 时 `feignAuthErrorDecoder()` 里的 `Assert.notNull(tokenFetcher, ...)` 照旧在启动期失败——失败点从 `FeignClientConfig` 构造挪到了 `FeignAuthErrorDecoder` Bean 创建，异常文案相应变化，其余行为与 1.18.0 一致
- `handleExpiredToken` 的首参由 `int status` 改为 `Integer detectedStatus`（私有方法，仅让 `RetryableException` 与 WARN 文案复用同一个「实际检测到的状态码」）

### 1.18.1 升级自查清单

- [ ] **配置无需改动**：无新增、删除或改名的配置键；Redis 锁的三个数值仍是内置默认值
- [ ] **依赖 `Retryer` 语义的地方注意 1 秒等待**：走默认 `Retryer` 时，命中过期令牌状态码后的重放现在固定先等约 1 秒（原约 100 毫秒），接口 P99 与熔断/超时时序需要按这个增量复核；业务侧 Feign 调用的 `socketTimeout` 若原本就贴着 1 秒，可能因此变成读超时
- [ ] **锁竞争失败更早出现**：`cache.provider: redis` 且同一 client 并发取号很高时，等待上限由约 30 秒降到约 12 秒，`Failed to acquire lock for key` 会比 1.18.0 更早出现
- [ ] **日志里可能新增一条 WARN**：`FeignAuth: service '...' has unsupported auth type '...'`。出现即说明该服务此前一直在发无鉴权头的请求（`auth.type` 拼错或整段 `auth` 缺失），升级到 1.19.0 前先把配置改对
- [ ] **`cache.provider: redis` 无需清缓存**：解锁脚本与令牌条目格式无关，升级不涉及数据迁移

## 1.18.0（已发布，2026-06-16，tag `5af3f00`）

相对 1.17.3 的变更汇总（区间只有 1 个提交 `5af3f00`，2026-06-16 17:45 +0800）。格式化工具引入版本：23 个文件、+623/−635，但忽略空白差异后有实际改动的源码文件只有 7 个。无新增配置项，鉴权流程与 Redis 键格式与 1.17.3 完全一致。发布 GitHub Release 时可直接取用本节。

### 新增

- **首次引入 `.editorconfig`**：`[*]` 声明 utf-8、lf、文件结尾换行、去行尾空白；`*.java` 为 4 空格缩进、`tab_width = 4`、`max_line_length = 120`，并用 `ij_java_*_count_to_use_import_on_demand = 999` 禁止 IDE 生成 `*` 通配导入、用 `keep_simple_methods/blocks_in_one_line = false` 禁止紧凑单行；yml 2 空格、xml 4 空格、md 保留行尾空白且不限行宽
- **`pom.xml` 增加 `com.diffplug.spotless:spotless-maven-plugin:2.30.0`**：java 段只启用 `removeUnusedImports` + `trimTrailingWhitespace` + `endWithNewline` 三项，没有接 Eclipse/Google 格式化器，也不做 import 排序

### 变更

- **`RedisTokenStore` 去掉裸类型（raw type）**：字段与构造器参数由 `RedisTemplate` 改为 `RedisTemplate<Object, Object>`，两处 `@SuppressWarnings("rawtypes")` 随之删除。运行时行为完全不变（键仍是 `String`，序列化器与 Redis 中的条目格式都不变），但这是一处**公共 API 签名变化**：原先能传任意类型的 `RedisTemplate`，现在传 `RedisTemplate<Object, Object>` 之外的自定义模板会编译不过。**1.19.0 里这对构造器又被 `(RedisConnectionFactory, Redis)`（另有 `(RedisTemplate<String, Object>, Redis)` 重载）取代**，所以这一签名只存在于 1.18.0～1.18.2
- **清理未使用的 import**：`RedisLockProvider`、`TokenFetcher`、`RedisTokenStore`、`FeignAuthErrorDecoderTest` 等；`tryLock` 里的 `setIfAbsent(...)` 按 120 列合并成单行
- **`README.md`**：安装片段版本号 1.17.3 → 1.18.0，末尾补上缺失的换行

### 与提交说明不符的两处，值得记录

- **「全量格式化源码」实际只覆盖了 3 个文件**：缩进从 tab 换成 4 空格的只有 `FeignAuthProperties`（288 → 0 行 tab）、`FeignAuthAutoConfiguration`（84 → 0）、`FeignAuthRequestInterceptor`（116 → 0）。其余仍是 tab：`FeignAuthStatusHandler`（194 行，一字未动）、`OAuth2TokenResponseParser`（152）、`TokenFetcher`（104）、`HeaderManager`（99）、`ServiceMatcher`（90）、`OAuth2TokenRequestClient`（77）、`PathUtils`（70）等；`RequestContext`（75 → 49）与 `TokenRequestContext`（58 → 39）减少的行数只是被删掉的 tab 缩进注释行，代码本体没动。本版之后 **27 个主源码文件里仍有 15 个是 tab 缩进**，与 `.editorconfig` 声明的 4 空格直接冲突，当前开发分支上这个比例没有改善（29 个文件里 17 个）
- **「配置构建期校验」没有生效**：`spotless-maven-plugin` 只写了 `<configuration>`，**没有 `<executions>` 绑定任何生命周期阶段**，因此 `mvn test` / `package` / `verify` 都不会检查或改动格式，只有显式执行 `mvn spotless:check` / `mvn spotless:apply` 才会跑。这一配置至今未修，所以格式约定目前只靠 IDE 与人工遵守

### 文档回归

- **`RequestContext` 与 `TokenRequestContext` 的成员级 Javadoc 被整段删除**（8 段 + 5 段 → 各剩 1 段类级注释，合计 −45 行）。这两个类是实现 `HeaderCustomizer` 时唯一要读的公共 SPI，删掉的内容包括：`getClient()` 返回的是**原始配置凭证**、不受 `request-fields` 字段名映射影响，因此适合直接用于 HMAC 计算；`getParameters()` 的 key 是映射后的字段名、返回不可修改视图；`getTemplate()` 上取 `queries()` / `method()` / `body()` 的用法；各路径访问器与 `getServiceName()` 的语义。**当前开发分支仍未补回**，恢复属纯文档工作、不影响行为

### 1.18.0 升级自查清单

- [ ] **行为与配置完全兼容 1.17.3**：无新增、删除或改名的配置键；鉴权流程、令牌缓存与锁的 Redis 键格式、异常类型均不变
- [ ] **仅直接 `new RedisTokenStore(...)` 并传自定义模板的代码可能编译失败**（裸类型 → `RedisTemplate<Object, Object>`）；只依赖 YAML 与自动装配的使用方无感
- [ ] **从源码构建时别指望构建期格式校验**：spotless 未绑定生命周期，改完代码需要手动 `mvn spotless:apply`，否则不会有任何提示
- [ ] **IDE 需启用 EditorConfig 支持**：IntelliJ IDEA 2021+ 内置并默认生效，Eclipse/VS Code 需装插件；注意本版本源码尚未按它统一格式，对既有文件执行「Reformat」会产生大量与功能无关的 diff
