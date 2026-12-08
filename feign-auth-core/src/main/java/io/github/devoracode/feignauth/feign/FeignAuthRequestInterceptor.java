package io.github.devoracode.feignauth.feign;

import feign.RequestInterceptor;
import feign.RequestTemplate;
import feign.template.UriUtils;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.support.AuthType;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.util.Assert;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Collectors;

/**
 * 向每个发出的 Feign 业务请求注入认证 header 及额外自定义 header 的
 * Feign {@link RequestInterceptor}。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Slf4j
public class FeignAuthRequestInterceptor implements RequestInterceptor, Ordered {

    private final ServiceMatcher serviceMatcher;

    private final TokenFetcher tokenFetcher;

    private final HeaderManager headerManager;

    private final FeignAuthProperties properties;

    private final Map<RequestTemplate, Set<String>> injectedHeaders = Collections.synchronizedMap(new WeakHashMap<>());

    public FeignAuthRequestInterceptor(ServiceMatcher serviceMatcher, TokenFetcher tokenFetcher,
                                       HeaderManager headerManager, FeignAuthProperties properties) {
        Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
        Assert.notNull(headerManager, "headerManager must not be null");
        Assert.notNull(properties, "properties must not be null");
        this.serviceMatcher = serviceMatcher;
        this.tokenFetcher = tokenFetcher;
        this.headerManager = headerManager;
        this.properties = properties;
    }

    /**
     * 提供 Spring 拦截器排序所用的最低优先级。
     * <p>例：{@code interceptor.getOrder() == Ordered.LOWEST_PRECEDENCE}。
     * @return 最低优先级的排序值
     */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * 根据模板当前的实际目标注入鉴权头和服务自定义头；重放时会先清理本拦截器此前写入的头。
     * <p>例：对已设置 Feign target 的模板调用 {@code interceptor.apply(template)}。
     * @param template 即将发送的请求模板；为 {@code null} 或缺少 Feign target 时不注入
     * @throws FeignAuthConfigurationException 目标或鉴权配置非法，或注入过程中请求目标被修改
     * @throws FeignAuthTokenException OAuth2 令牌获取失败
     */
    @Override
    public void apply(RequestTemplate template) {
        if (template == null) {
            return;
        }
        removeInjectedHeaders(template);
        if (template.feignTarget() == null) {
            return;
        }

        String templatePath = template.path();
        String defaultUrl = UriUtils.isAbsolute(templatePath) ? null : template.feignTarget().url();
        UrlParts destination = resolveDestination(template, templatePath, defaultUrl);
        String baseUrl = destination.getBaseUrl();
        String requestPath = destination.getRequestPath();

        ResolvedService resolved = this.serviceMatcher.match(baseUrl, requestPath);
        if (resolved == null) {
            if (this.properties.isFailOnNoMatch()) {
                throw new FeignAuthConfigurationException(
                    "FeignAuth: no service config matched for baseUrl=" + baseUrl + ", path=" + requestPath
                        + "; configured services: " + describeConfiguredServices()
                        + "; the effective Feign request URL must point to the same scheme/host/port as"
                        + " feign-auth.services.<name>.base-url (default ports 80/443 are normalized, a base-url path is"
                        + " treated as an outer prefix for path matching)"
                        + "; set feign-auth.fail-on-no-match=false to send unmatched requests without auth headers");
            }
            if (log.isWarnEnabled()) {
                log.warn("FeignAuth: no service matched for baseUrl={}, path={}; sending without auth",
                    baseUrl, requestPath);
            }
            return;
        }

        FeignAuthProperties.Auth auth = resolved.getService().getAuth();
        // ServiceMatcher 已拒绝非法 auth，此处仅作防御
        if (auth == null) {
            throw new FeignAuthConfigurationException("FeignAuth: service '" + resolved.getServiceName()
                + "' has no auth config — fix feign-auth.services." + resolved.getServiceName() + ".auth");
        }

        // 认证类型只解析一次：isApiKey()/isOAuth2() 各自都要重扫一遍枚举，而本方法每个请求都会执行
        AuthType authType = AuthType.from(auth.getType());
        String authHeader;
        if (authType == AuthType.API_KEY) {
            authHeader = applyApiKey(template, resolved, auth, requestPath);
        } else if (authType == AuthType.OAUTH2) {
            authHeader = applyOAuth2(template, resolved, auth, requestPath);
        } else {
            throw new FeignAuthConfigurationException("FeignAuth: service '" + resolved.getServiceName()
                + "' has unsupported auth.type '" + auth.getType()
                + "', expected 'oauth2' or 'api-key'");
        }

        applyAndTrackRequestHeaders(template, resolved, requestPath, authHeader);
        if (!templatePath.equals(template.path())
            || (defaultUrl != null && (template.feignTarget() == null
                || !defaultUrl.equals(template.feignTarget().url())))) {
            removeInjectedHeaders(template);
            throw new FeignAuthConfigurationException(
                "FeignAuth: request destination changed during header customization"
                    + "; set the target before authentication");
        }
    }

    /** 优先使用绝对目标，否则在模板副本上按 Feign 规则拼接请求地址。 */
    private static UrlParts resolveDestination(RequestTemplate template, String templatePath, String defaultUrl) {
        try {
            String requestUrl = (defaultUrl == null) ? templatePath
                : RequestTemplate.from(template).target(defaultUrl).path();
            return UrlParts.parse(requestUrl);
        } catch (IllegalArgumentException ex) {
            throw new FeignAuthConfigurationException("FeignAuth: cannot resolve a valid HTTP(S) request URL");
        }
    }

    /** 应用自定义头并跟踪这次写入的鉴权头及发生变化的头，供后续清理。 */
    private void applyAndTrackRequestHeaders(RequestTemplate template, ResolvedService resolved, String requestPath,
                                             String authHeader) {
        Map<String, Collection<String>> before = template.headers();
        Set<String> injected = new HashSet<>();
        injected.add(authHeader);
        try {
            this.headerManager.applyRequestHeaders(
                resolved.getServiceName(), resolved.getService(), requestPath, template);
        } finally {
            template.headers().forEach((name, values) -> {
                if (!values.equals(before.get(name))) {
                    injected.add(name);
                }
            });
            this.injectedHeaders.put(template, injected);
        }
        warnIfAuthHeaderLost(before, template.headers(), authHeader, resolved.getServiceName());
    }

    /**
     * 认证头被顶掉或被移除时记一条 WARN。
     *
     * <p>{@code request-headers} 与定制器都跑在认证头之后，合并进模板时又是「先清除同名
     * Header 再写入」——同名即覆盖：请求带着错误凭证发出，远端只回 401，本地毫无线索。
     * starter 不替使用方改回去（那是它的本意），但必须留下痕迹。
     *
     * <p>{@code RequestTemplate#headers()} 返回的是大小写不敏感的快照（{@code TreeMap} +
     * {@code CASE_INSENSITIVE_ORDER}），所以写 {@code authorization} 同样会被算作顶掉了
     * {@code Authorization}。
     */
    private static void warnIfAuthHeaderLost(Map<String, Collection<String>> before,
                                              Map<String, Collection<String>> after, String authHeader,
                                              String serviceName) {
        if (!log.isWarnEnabled()) {
            return;
        }
        Collection<String> original = before.get(authHeader);
        if (original == null) {
            return;
        }
        Collection<String> current = after.get(authHeader);
        if (current == null || !current.equals(original)) {
            log.warn("FeignAuth: the auth header '{}' for service '{}' was overwritten or removed by a"
                + " same-named request-headers entry or HeaderCustomizer; the request is sent without the"
                + " intended credential", authHeader, serviceName);
        }
    }

    /** 清除本拦截器为当前模板登记的头，避免重放时继续携带旧凭证。 */
    private void removeInjectedHeaders(RequestTemplate template) {
        Set<String> headers = this.injectedHeaders.remove(template);
        if (headers != null) {
            headers.forEach(template::removeHeader);
        }
    }

    /**
     * 解析应当处理给定请求的配置服务。
     * <p>例：{@code interceptor.matchService("https://api.example.com", "/v1/orders")}。
     *
     * @param baseUrl     Feign target 的基础 URL
     * @param requestPath 归一化后的请求路径
     * @return 解析得到的服务；若无匹配服务则返回 {@code null}
     */
    public ResolvedService matchService(String baseUrl, String requestPath) {
        return this.serviceMatcher.match(baseUrl, requestPath);
    }

    /** 校验并注入静态 API Key，返回写入的头名以便清理。 */
    private String applyApiKey(RequestTemplate template, ResolvedService resolved, FeignAuthProperties.Auth auth,
                               String requestPath) {
        if (StringUtils.isBlank(auth.getValue())) {
            throw new FeignAuthConfigurationException(
                "API key value is required for service: " + resolved.getServiceName());
        }
        String headerName = auth.resolveHeaderName();
        String headerValue = prefix(auth) + auth.getValue();
        setHeader(template, headerName, headerValue);
        if (log.isDebugEnabled()) {
            log.debug("FeignAuth [api-key] service='{}' header='{}' path={}",
                resolved.getServiceName(), headerName, requestPath);
        }
        return headerName;
    }

    /** 按服务内路径取令牌并注入鉴权头；已分类的配置与取号异常会原样传播。 */
    private String applyOAuth2(RequestTemplate template, ResolvedService resolved, FeignAuthProperties.Auth auth,
                               String requestPath) {
        if (this.tokenFetcher == null) {
            throw new FeignAuthConfigurationException(
                "FeignAuth: service '" + resolved.getServiceName()
                    + "' is OAuth2 but no TokenFetcher is available; enable feign-auth auto-configuration"
                    + " or register a TokenFetcher bean");
        }
        String token;
        try {
            token = this.tokenFetcher.getToken(resolved.getServiceName(), resolved.routePathOr(requestPath));
        } catch (RuntimeException ex) {
            String errorMessage = "FeignAuth [oauth2] failed to obtain token for service='"
                + resolved.getServiceName() + "', path=" + requestPath;
            if (log.isErrorEnabled()) {
                log.error("{}: {}", errorMessage, ex.getMessage(), ex);
            }
            if (ex instanceof FeignAuthConfigurationException || ex instanceof FeignAuthTokenException) {
                throw ex;
            }
            throw new FeignAuthTokenException(errorMessage, ex);
        }
        String headerName = auth.resolveHeaderName();
        String headerValue = prefix(auth) + token;
        setHeader(template, headerName, headerValue);
        if (log.isDebugEnabled()) {
            log.debug("FeignAuth [oauth2] service='{}' header='{}' path={}",
                resolved.getServiceName(), headerName, requestPath);
        }
        return headerName;
    }

    /**
     * 取凭证前缀；未配置或纯空白时返回空串，避免拼接出字面量 {@code null} 或多余空格。
     * <p>非空白前缀原样保留（{@code "Bearer "} 的尾随空格有意义）。
     */
    private static String prefix(FeignAuthProperties.Auth auth) {
        String prefix = auth.getTokenPrefix();
        return StringUtils.isBlank(prefix) ? "" : prefix;
    }

    /** 先清除同名头再写入新值，避免 Feign 重放在旧头后追加。 */
    private static void setHeader(RequestTemplate template, String name, String value) {
        template.header(name);
        template.header(name, value);
    }

    /** 为匹配失败生成服务名和 base-url 摘要，不读取鉴权字段。 */
    private String describeConfiguredServices() {
        Map<String, FeignAuthProperties.Service> services = this.properties.getServices();
        if (services == null || services.isEmpty()) {
            return "<none configured>";
        }
        return services.entrySet().stream()
            // 按服务名排序：输出顺序不能依赖 Map 的迭代序——配置绑定得到的顺序由哈希分布决定，
            // 同一份配置两次报错的文本顺序不一致就没法 diff。键可能为 null（程序化装配），
            // 比较器按 nullsFirst 处理，避免在错误信息构造路径上抛 NPE 盖掉真正的原因
            .sorted(Map.Entry.comparingByKey(Comparator.nullsFirst(Comparator.naturalOrder())))
            .map(entry -> entry.getKey() + " -> "
                + (entry.getValue() == null ? "<empty>" : entry.getValue().getBaseUrl()))
            .collect(Collectors.joining(", ", "[", "]"));
    }

}
