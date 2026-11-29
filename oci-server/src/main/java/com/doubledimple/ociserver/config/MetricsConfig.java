package com.doubledimple.ociserver.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 安全的全局 CORS 配置：禁止对任意来源开启携带凭据的跨域放行，
 * 默认仅允许本机开发环回源；如需允许特定前端域名，可通过 oci.cors.allowed-origins 显式配置。
 */
@Configuration
public class MetricsConfig {

    @Value("${oci.cors.allowed-origins:}")
    private String allowedOriginsProperty;

    @Bean
    public CorsFilter corsFilter() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", buildCorsConfiguration(allowedOriginsProperty));
        return new CorsFilter(source);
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
}
