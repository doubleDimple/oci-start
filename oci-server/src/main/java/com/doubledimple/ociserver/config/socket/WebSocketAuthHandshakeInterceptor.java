package com.doubledimple.ociserver.config.socket;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.doubledimple.ocicommon.utils.IpUtils;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import com.doubledimple.ociserver.service.LoginAttemptService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Enforces IP-ban, Sa-Token session authentication, query-token rejection, and same-origin
 * (anti-CSWSH) validation before upgrading any WebSocket connection ({@code /log/ws},
 * {@code /ws/ssh}, {@code /ws/console}, {@code /ws/rescue}, {@code /ws/aiChat}, {@code /ws/monitor}).
 *
 * <p>Spring MVC {@code WebMvcConfigurer.addInterceptors} does NOT run on
 * {@code WebSocketHandlerMapping}, so every WebSocket endpoint MUST register this interceptor.</p>
 */
@Slf4j
@Component
public class WebSocketAuthHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_LOGIN_ID = "wsLoginId";
    public static final String ATTR_TOKEN_VALUE = "wsTokenValue";

    private final Supplier<AuthenticatedPrincipal> principalResolver;
    private Consumer<String> ipBanChecker;

    @Autowired
    public WebSocketAuthHandshakeInterceptor(
            @Autowired(required = false) LoginAttemptService loginAttemptService) {
        this(() -> {
            StpUtil.checkLogin();
            String loginId = StpUtil.getLoginIdAsString();
            String tokenValue = StpUtil.getTokenValue();
            return new AuthenticatedPrincipal(loginId, tokenValue);
        }, loginAttemptService == null ? null : loginAttemptService::assertAllowed);
    }

    /** Package-private constructor for unit testing without global SaToken static state. */
    WebSocketAuthHandshakeInterceptor(Supplier<String> loginVerifier) {
        this(() -> {
            String loginId = loginVerifier.get();
            return new AuthenticatedPrincipal(loginId, loginId == null ? null : "test-token-" + loginId);
        }, null);
    }

    /** Package-private constructor for unit testing IP ban and token capture. */
    WebSocketAuthHandshakeInterceptor(
            Supplier<AuthenticatedPrincipal> principalResolver,
            Consumer<String> ipBanChecker) {
        this.principalResolver = principalResolver;
        this.ipBanChecker = ipBanChecker;
    }

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes) {
        HttpServletRequest servletRequest = request instanceof ServletServerHttpRequest
                ? ((ServletServerHttpRequest) request).getServletRequest()
                : null;
        HttpServletResponse servletResponse = response instanceof ServletServerHttpResponse
                ? ((ServletServerHttpResponse) response).getServletResponse()
                : null;
        String path = request != null && request.getURI() != null ? request.getURI().getPath() : "unknown";
        String clientIp = servletRequest != null ? IpUtils.getClientIpAddress(servletRequest) : "unknown";

        // 0. Reject banned client IPs before doing anything else
        if (ipBanChecker != null && servletRequest != null) {
            try {
                ipBanChecker.accept(clientIp);
            } catch (IpBannedException e) {
                log.warn("[WebSocketAuth] 拒绝已封禁 IP 的 WebSocket 握手: path={}, ip={}", path, clientIp);
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            } catch (Exception e) {
                log.warn("[WebSocketAuth] IP 封禁检查异常，按安全优先拒绝握手: path={}, ip={}", path, clientIp);
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
        }

        // 1. Reject tokens passed in URL query string to prevent token leakage in proxy/access logs
        if (hasQueryTokenParameter(request)) {
            log.warn("[WebSocketAuth] 拒绝 URL 查询参数携带凭据的 WebSocket 握手: path={}, ip={}", path, clientIp);
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 2. Require valid authenticated Sa-Token session before upgrading (ensure RequestContext is bound)
        AuthenticatedPrincipal principal;
        RequestAttributes previousAttributes = RequestContextHolder.getRequestAttributes();
        boolean boundRequestContext = false;
        if (previousAttributes == null && servletRequest != null) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servletRequest, servletResponse));
            boundRequestContext = true;
        }
        try {
            principal = principalResolver.get();
            if (principal == null
                    || principal.loginId == null || principal.loginId.trim().isEmpty()
                    || principal.tokenValue == null || principal.tokenValue.trim().isEmpty()) {
                log.warn("[WebSocketAuth] 拒绝未登录 WebSocket 握手: path={}, ip={}", path, clientIp);
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
        } catch (NotLoginException e) {
            log.warn("[WebSocketAuth] 拒绝未登录 WebSocket 握手: path={}, ip={}", path, clientIp);
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        } catch (Exception e) {
            log.warn("[WebSocketAuth] WebSocket 登录态校验失败: path={}, ip={}, err={}",
                    path, clientIp, e.getClass().getSimpleName());
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        } finally {
            if (boundRequestContext) {
                RequestContextHolder.resetRequestAttributes();
            }
        }

        // 3. Anti-CSWSH Origin check for browser requests (native desktop clients omit Origin)
        if (servletRequest != null && !isAllowedOrigin(servletRequest)) {
            log.warn("[WebSocketAuth] 拒绝跨站 WebSocket 握手: path={}, ip={}, origin={}",
                    path, clientIp, servletRequest.getHeader("Origin"));
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        if (attributes != null) {
            attributes.put(ATTR_LOGIN_ID, principal.loginId);
            attributes.put(ATTR_TOKEN_VALUE, principal.tokenValue);
        }
        return true;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception) {
        // No-op
    }

    static boolean hasQueryTokenParameter(ServerHttpRequest request) {
        if (request == null || request.getURI() == null) {
            return false;
        }
        String query = request.getURI().getRawQuery();
        if (query == null || query.isEmpty()) {
            return false;
        }
        String tokenName = "satoken";
        try {
            if (SaManager.getConfig() != null && SaManager.getConfig().getTokenName() != null
                    && !SaManager.getConfig().getTokenName().trim().isEmpty()) {
                tokenName = SaManager.getConfig().getTokenName().trim();
            }
        } catch (Exception ignored) {
            // Fallback to default token name in unit test contexts without SaManager initialized.
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (tokenName.equalsIgnoreCase(key) || "satoken".equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    static boolean isAllowedOrigin(HttpServletRequest request) {
        String originHeader = request.getHeader("Origin");
        if (originHeader == null || originHeader.trim().isEmpty()) {
            // Native clients (macOS / Windows) do not send a browser Origin header.
            return true;
        }
        URI origin;
        try {
            origin = new URI(originHeader.trim());
        } catch (URISyntaxException e) {
            return false;
        }
        if (origin.getScheme() == null || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null
                || (origin.getRawPath() != null && !origin.getRawPath().isEmpty())) {
            return false;
        }
        String scheme = origin.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        String originHost = unbracket(origin.getHost()).toLowerCase();
        int originPort = origin.getPort() > 0 ? origin.getPort() : ("https".equals(scheme) ? 443 : 80);

        // Parse request Host header (preferred behind reverse proxy), fallback to serverName/serverPort
        String hostHeader = request.getHeader("Host");
        String targetHost;
        int targetPort;
        boolean explicitTargetPort;
        if (hostHeader != null && !hostHeader.trim().isEmpty()) {
            HostPort parsed = parseHostHeader(hostHeader.trim());
            if (parsed == null) {
                return false;
            }
            targetHost = parsed.host;
            targetPort = parsed.port;
            explicitTargetPort = parsed.port > 0;
        } else {
            String serverName = request.getServerName();
            if (serverName == null || serverName.trim().isEmpty()) {
                return false;
            }
            targetHost = unbracket(serverName.trim()).toLowerCase();
            targetPort = request.getServerPort();
            explicitTargetPort = targetPort > 0;
        }

        // Allow local Vite dev proxy (loopback Origin -> loopback backend)
        if (isLoopbackHost(originHost) && isLoopbackHost(targetHost)) {
            return true;
        }

        if (!originHost.equalsIgnoreCase(targetHost)) {
            return false;
        }
        if (explicitTargetPort) {
            return originPort == targetPort;
        }
        // No explicit port in Host header (e.g. standard 80/443 or HTTPS-terminating Nginx)
        return originPort == 80 || originPort == 443 || originPort == request.getServerPort();
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host) || IpWhitelistService.isLoopbackIp(host);
    }

    private static String unbracket(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static HostPort parseHostHeader(String raw) {
        if (raw.contains("/") || raw.contains("@") || raw.contains(" ")) {
            return null;
        }
        try {
            URI u = new URI("http://" + raw);
            if (u.getHost() == null || u.getRawUserInfo() != null) {
                return null;
            }
            return new HostPort(unbracket(u.getHost()).toLowerCase(), u.getPort());
        } catch (URISyntaxException e) {
            return null;
        }
    }

    static final class AuthenticatedPrincipal {
        final String loginId;
        final String tokenValue;

        AuthenticatedPrincipal(String loginId, String tokenValue) {
            this.loginId = loginId;
            this.tokenValue = tokenValue;
        }
    }

    private static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }
}
