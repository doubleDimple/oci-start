package com.doubledimple.ociserver.config;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.spring.SaTokenContextForSpring;
import cn.dev33.satoken.stp.StpUtil;

import com.doubledimple.ociserver.config.filter.RsaDecryptionFilter;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.PostConstruct;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

@Slf4j
@Configuration
public class SaTokenConfig implements WebMvcConfigurer {

    @Autowired
    @Lazy
    private SystemConfigService systemConfigService;

    @Autowired
    private RestTemplate restTemplate;

    @PostConstruct
    public void initSaTokenContext() {
        SaManager.setSaTokenContext(new SaTokenContextForSpring());
    }

    @Bean
    public FilterRegistrationBean<RsaDecryptionFilter> rsaDecryptionFilter() {
        FilterRegistrationBean<RsaDecryptionFilter> bean = new FilterRegistrationBean<>();
        bean.setFilter(new RsaDecryptionFilter(systemConfigService, restTemplate));
        bean.addUrlPatterns("/perform_login");
        bean.setOrder(10);
        return bean;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
                try {
                    StpUtil.checkLogin();
                    return true;
                } catch (NotLoginException e) {
                    response.setHeader("Cache-Control", "no-store");
                    String xRequestedWith = request.getHeader("X-Requested-With");
                    String accept = request.getHeader("Accept");
                    boolean isAjax = "XMLHttpRequest".equals(xRequestedWith)
                            || (accept != null && accept.contains("application/json"));
                    if (isAjax) {
                        response.setStatus(401);
                        response.setContentType("application/json;charset=utf-8");
                        response.getWriter().write("{\"code\":401,\"message\":\"未登录或登录已过期\"}");
                    } else {
                        response.sendRedirect(request.getContextPath() + "/login");
                    }
                    return false;
                }
            }
        })
                .addPathPatterns("/**")
                .excludePathPatterns(
                        "/login",
                        "/m/login",
                        "/forbidden",
                        "/api/auth/bootstrap",
                        "/api/auth/verify-tenancy",
                        "/api/auth/reset-tenancy",
                        "/api/auth/verify-security-question",
                        "/api/vault/status",
                        // [TEMP_RESET_PWD] 应急本机重置密码接口（默认注释关闭，详见 tasks/local-password-reset-guide.md）
                        // "/api/temp/local-reset-password",
                        "/perform_login",
                        "/perform_logout",
                        "/api/register-first-user",
                        "/api/disTurnstile",
                        "/api/github/login/url",
                        "/api/github/callback",
                        "/api/github/status",
                        "/api/google/login/url",
                        "/api/google/callback",
                        // 忘记密码接口已停用："/api/send-reset-code",
                        // 忘记密码接口已停用："/api/verify-reset-code",
                        // 忘记密码接口已停用："/api/reset-password",
                        "/api/config/mfa-enabled",
                        "/api/config/turnstile",
                        "/api/config/message-enabled",
                        "/api/send-verification-code",
                        "/api/network-quality/agent/poll",
                        "/api/network-quality/agent/report",
                        // 资源探针使用安装时签发的 Bearer 凭据，安装和卸载仍需登录。
                        "/api/monitor/report",
                        "/js/**",
                        "/images/**",
                        "/script/**",
                        "/assets/**",
                        "/index.html",
                        "/favicon.svg",
                        "/favicon.ico",
                        "/oci-start/open-api/**",
                        "/error"
                );
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
