package com.doubledimple.ociserver.config.socket;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.doubledimple.ocicommon.utils.IpUtils;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import javax.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Enforces Sa-Token session authentication and same-origin (anti-CSWSH) validation before
 * upgrading any WebSocket connection ({@code /log/ws}, {@code /ws/ssh}, {@code /ws/console},
 * {@code /ws/rescue}, {@code /ws/aiChat}, {@code /ws/monitor}).
 *
 * <p>Spring MVC {@code WebMvcConfigurer.addInterceptors} does NOT run on
 * {@code WebSocketHandlerMapping}, so every WebSocket endpoint MUST register this interceptor.</p>
 */
@Slf4j
@Component
public class WebSocketAuthHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_LOGIN_ID = "wsLoginId";

    private final Supplier<String> loginVerifier;

    public WebSocketAuthHandshakeInterceptor() {
        this(() -> {
            StpUtil.checkLogin();
            return StpUtil.getLoginIdAsString();
        });
    }

    /** Package-private constructor for unit testing without global SaToken static state. */
    WebSocketAuthHandshakeInterceptor(Supplier<String> loginVerifier) {
        this.loginVerifier = loginVerifier;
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
        String path = request != null && request.getURI() != null ? request.getURI().getPath() : "unknown";
        String clientIp = servletRequest != null ? IpUtils.getClientIpAddress(servletRequest) : "unknown";

        // 1. Require valid authenticated Sa-Token session before upgrading
        String loginId;
        try {
            loginId = loginVerifier.get();
            if (loginId == null || loginId.trim().isEmpty()) {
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
        }

        // 2. Anti-CSWSH Origin check for browser requests (native desktop clients omit Origin)
        if (servletRequest != null && !isAllowedOrigin(servletRequest)) {
            log.warn("[WebSocketAuth] 拒绝跨站 WebSocket 握手: path={}, ip={}, origin={}",
                    path, clientIp, servletRequest.getHeader("Origin"));
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        if (attributes != null) {
            attributes.put(ATTR_LOGIN_ID, loginId);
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

    private static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }
}
