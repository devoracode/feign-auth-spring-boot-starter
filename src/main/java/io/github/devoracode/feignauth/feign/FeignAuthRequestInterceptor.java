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
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.core.Ordered;
import org.springframework.util.Assert;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Collectors;

/**
 * 向每个发出的 Feign 业务请求注入认证 header 及额外自定义 header 的
 * Feign {@link RequestInterceptor}。
 *
 * @author Wenjie Liu
 * @since 1.0.0
 */
public class FeignAuthRequestInterceptor implements RequestInterceptor, Ordered {

    private static final Log logger = LogFactory.getLog(FeignAuthRequestInterceptor.class);

    private final ServiceMatcher serviceMatcher;

    private final TokenFetcher tokenFetcher;

    private final HeaderManager headerManager;

    private final FeignAuthProperties properties;

    // 未匹配到服务时每个请求都会走到这里（fail-on-no-match=false 是使用方的显式选择），同一 baseUrl 只提醒一次
    private final WarnThrottle noMatchWarnings = new WarnThrottle();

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

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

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
            if (this.noMatchWarnings.shouldWarn(baseUrl)) {
                logger.warn("FeignAuth: no service config matched for baseUrl=" + baseUrl + ", path=" + requestPath
                    + " — request will be sent without auth header; this warning is logged once per baseUrl,"
                    + " later occurrences are logged at debug level");
            } else if (logger.isDebugEnabled()) {
                logger.debug("FeignAuth: no service config matched for baseUrl=" + baseUrl + ", path=" + requestPath
                    + " — request will be sent without auth header");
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

    private static UrlParts resolveDestination(RequestTemplate template, String templatePath, String defaultUrl) {
        try {
            String requestUrl = (defaultUrl == null) ? templatePath
                : RequestTemplate.from(template).target(defaultUrl).path();
            return UrlParts.parse(requestUrl);
        } catch (IllegalArgumentException ex) {
            throw new FeignAuthConfigurationException("FeignAuth: cannot resolve a valid HTTP(S) request URL");
        }
    }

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
    }

    private void removeInjectedHeaders(RequestTemplate template) {
        Set<String> headers = this.injectedHeaders.remove(template);
        if (headers != null) {
            headers.forEach(template::removeHeader);
        }
    }

    /**
     * 解析应当处理给定请求的配置服务。
     *
     * @param baseUrl     Feign target 的基础 URL
     * @param requestPath 归一化后的请求路径
     * @return 解析得到的服务；若无匹配服务则返回 {@code null}
     */
    public ResolvedService matchService(String baseUrl, String requestPath) {
        return this.serviceMatcher.match(baseUrl, requestPath);
    }

    private String applyApiKey(RequestTemplate template, ResolvedService resolved, FeignAuthProperties.Auth auth,
                               String requestPath) {
        if (StringUtils.isBlank(auth.getValue())) {
            throw new FeignAuthConfigurationException(
                "API key value is required for service: " + resolved.getServiceName());
        }
        String headerName = auth.resolveHeaderName();
        String headerValue = prefix(auth) + auth.getValue();
        setHeader(template, headerName, headerValue);
        if (logger.isDebugEnabled()) {
            logger.debug("FeignAuth [api-key] service='" + resolved.getServiceName() + "' header='" + headerName
                + "' path=" + requestPath);
        }
        return headerName;
    }

    private String applyOAuth2(RequestTemplate template, ResolvedService resolved, FeignAuthProperties.Auth auth,
                               String requestPath) {
        Assert.notNull(this.tokenFetcher, "tokenFetcher must not be null for OAuth2 services");
        String token;
        try {
            token = this.tokenFetcher.getToken(resolved.getServiceName(), resolved.routePathOr(requestPath));
        } catch (RuntimeException ex) {
            String errorMessage = "FeignAuth [oauth2] failed to obtain token for service='"
                + resolved.getServiceName() + "', path=" + requestPath;
            if (logger.isErrorEnabled()) {
                logger.error(errorMessage + ": " + ex.getMessage(), ex);
            }
            if (ex instanceof FeignAuthConfigurationException || ex instanceof FeignAuthTokenException) {
                throw ex;
            }
            throw new FeignAuthTokenException(errorMessage, ex);
        }
        String headerName = auth.resolveHeaderName();
        String headerValue = prefix(auth) + token;
        setHeader(template, headerName, headerValue);
        if (logger.isDebugEnabled()) {
            logger.debug("FeignAuth [oauth2] service='" + resolved.getServiceName() + "' header='" + headerName
                + "' path=" + requestPath);
        }
        return headerName;
    }

    private static String prefix(FeignAuthProperties.Auth auth) {
        String prefix = auth.getTokenPrefix();
        return StringUtils.defaultString(prefix);
    }

    // header() 是追加语义，且 Feign 重试时会在同一个 template 上重新执行拦截器，因此先清除同名 header。
    private static void setHeader(RequestTemplate template, String name, String value) {
        template.header(name);
        template.header(name, value);
    }

    private String describeConfiguredServices() {
        Map<String, FeignAuthProperties.Service> services = this.properties.getServices();
        if (services == null || services.isEmpty()) {
            return "<none configured>";
        }
        return services.entrySet().stream()
            .map(entry -> entry.getKey() + " -> "
                + (entry.getValue() == null ? "<empty>" : entry.getValue().getBaseUrl()))
            .collect(Collectors.joining(", ", "[", "]"));
    }

}
