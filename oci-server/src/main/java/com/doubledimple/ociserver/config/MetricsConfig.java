package com.doubledimple.ociserver.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 安全的全局 CORS 配置：禁止对任意来源开启携带凭据的跨域放行，
 * 默认仅允许本机开发环回源；如需允许特定前端域名，可通过 oci.cors.allowed-origins 显式配置。
 *
 * <p>同时兼容 HTTPS 反向代理（如 Nginx 终止 TLS 并配合 {@code server.forward-headers-strategy=none}）场景：
 * 当浏览器对同源 ES Module 脚本（{@code <script type="module" crossorigin>}）或表单/API POST 携带
 * {@code Origin: https://<同主机>} 时，识别为反代后的同源请求并直接放行（不附加
 * {@code Access-Control-Allow-Origin} 响应头），避免被 Spring 误判为跨域而返回 403。</p>
 */
@Configuration
public class MetricsConfig {

    @Value("${oci.cors.allowed-origins:}")
    private String allowedOriginsProperty;

    @Bean
    public CorsFilter corsFilter() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", buildCorsConfiguration(allowedOriginsProperty));
        CorsFilter filter = new CorsFilter(source);
        filter.setCorsProcessor(new ReverseProxyAwareCorsProcessor());
        return filter;
    }

    static CorsConfiguration buildCorsConfiguration(String configuredOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowCredentials(true);
        List<String> explicitOrigins = configuredOrigins == null
                ? java.util.Collections.emptyList()
                : Arrays.stream(configuredOrigins.split(","))
                        .map(String::trim)
                        .filter(origin -> !origin.isEmpty() && !"*".equals(origin))
                        .collect(Collectors.toList());
        if (explicitOrigins.isEmpty()) {
            config.addAllowedOriginPattern("http://localhost:*");
            config.addAllowedOriginPattern("http://127.0.0.1:*");
            config.addAllowedOriginPattern("http://[::1]:*");
        } else {
            explicitOrigins.forEach(config::addAllowedOrigin);
        }
        config.setAllowedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Requested-With", "X-CSRF-TOKEN", "X-Verify-Code", "Accept"
        ));
        config.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        config.setMaxAge(3600L);
        return config;
    }

    /**
     * 判断请求是否为经过 Nginx 等反代转发的同源请求（例如浏览器访问 https://domain，
     * Nginx 卸载 HTTPS 后以 HTTP 转发至本机 Tomcat，导致 Tomcat 看到的 scheme=http 与 Origin=https 不一致）。
     */
    static boolean isSameOriginBehindReverseProxy(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String originHeader = request.getHeader("Origin");
        if (originHeader == null || originHeader.trim().isEmpty()) {
            return false;
        }
        URI origin;
        try {
            origin = new URI(originHeader.trim());
        } catch (URISyntaxException e) {
            return false;
        }
        if (origin.getScheme() == null || origin.getHost() == null
                || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null
                || origin.getRawFragment() != null
                || (origin.getRawPath() != null && !origin.getRawPath().isEmpty())) {
            return false;
        }
        String originScheme = origin.getScheme().toLowerCase();
        if (!"http".equals(originScheme) && !"https".equals(originScheme)) {
            return false;
        }
        String originHost = unbracket(origin.getHost()).toLowerCase();
        int originPort = origin.getPort() > 0 ? origin.getPort() : ("https".equals(originScheme) ? 443 : 80);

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

        if (!originHost.equalsIgnoreCase(targetHost)) {
            return false;
        }
        if (explicitTargetPort) {
            if (originPort == targetPort) {
                return true;
            }
            // Some proxies explicitly send Host: domain:80 while terminating HTTPS on 443
            return targetPort == 80 && "https".equals(originScheme) && originPort == 443
                    && "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
        }
        // Host header omitted port (e.g. Nginx `proxy_set_header Host $host;`).
        // If X-Forwarded-Port is explicitly provided, enforce it; otherwise allow same-host origin
        // without issuing any Access-Control-Allow-Origin response header.
        String forwardedPortHeader = request.getHeader("X-Forwarded-Port");
        if (forwardedPortHeader != null && !forwardedPortHeader.trim().isEmpty()) {
            String firstPort = forwardedPortHeader.split(",")[0].trim();
            try {
                int forwardedPort = Integer.parseInt(firstPort);
                if (forwardedPort > 0 && forwardedPort <= 65535) {
                    return originPort == forwardedPort;
                }
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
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

    static final class ReverseProxyAwareCorsProcessor extends DefaultCorsProcessor {
        @Override
        public boolean processRequest(
                CorsConfiguration config,
                HttpServletRequest request,
                HttpServletResponse response) throws IOException {
            if (!CorsUtils.isPreFlightRequest(request) && isSameOriginBehindReverseProxy(request)) {
                return true;
            }
            return super.processRequest(config, request, response);
        }
    }
}
