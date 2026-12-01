package com.doubledimple.ociserver.config.filter;

import com.doubledimple.ocicommon.utils.RsaUtils;
import com.doubledimple.ociserver.pojo.request.TurnstileConfig;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.login.ParameterRequestWrapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Map;

import static com.doubledimple.ocicommon.utils.IpUtils.getClientIpAddress;

import static com.doubledimple.ocicommon.constant.Constants.RSA_PRIVATE_KEY;
import static com.doubledimple.ocicommon.constant.Constants.RSA_PUBLIC_KEY;

/**
 * @version 1.0.0
 * @ClassName RsaDecryptionFilter
 * @Description RSA 密码解密 + Cloudflare Turnstile 人机验证过滤器
 * @Author doubleDimple
 * @Date 2026-02-06 09:09
 */
@Slf4j
public class RsaDecryptionFilter extends OncePerRequestFilter {

    private static final String TURNSTILE_VERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";
    private static final String TURNSTILE_RESPONSE_PARAM = "cf-turnstile-response";

    private final SystemConfigService systemConfigService;
    private final RestTemplate restTemplate;

    public RsaDecryptionFilter(SystemConfigService systemConfigService, RestTemplate restTemplate) {
        this.systemConfigService = systemConfigService;
        this.restTemplate = restTemplate;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        if ("/perform_login".equals(request.getServletPath()) && "POST".equalsIgnoreCase(request.getMethod())) {

            // ---- Turnstile 验证 ----
            if (!verifyTurnstileIfEnabled(request, response)) {
                return;
            }

            // ---- RSA 密码解密 ----
            String encryptedPassword = request.getParameter("password");
            HttpSession session = request.getSession(false);
            String privateKey = (session != null) ? (String) session.getAttribute(RSA_PRIVATE_KEY) : null;
            if (encryptedPassword != null && privateKey != null) {
                try {
                    String formattedPwd = encryptedPassword.trim().replace(" ", "+");
                    String rawPassword = RsaUtils.decrypt(formattedPwd, privateKey);
                    if (rawPassword != null) {
                        ParameterRequestWrapper wrapper = new ParameterRequestWrapper(request);
                        wrapper.setParameter("password", rawPassword);
                        filterChain.doFilter(wrapper, response);
                        return;
                    }
                } catch (Exception e) {
                    log.warn("【登录拒绝】RSA 密码解密失败，拒绝明文降级。IP: {}, 异常类型: {}",
                            getClientIpAddress(request), e.getClass().getSimpleName());
                    rejectEncryptionFailure(request, response);
                    return;
                }
            } else {
                if (encryptedPassword != null) {
                    log.warn("【异常登录告警】未获取到RSA私钥，回退至明文验证,请尽快升级到最新版本。IP: {}, User-Agent: {}",
                            getClientIpAddress(request), request.getHeader("User-Agent"));
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    private void rejectEncryptionFailure(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String accept = request.getHeader("Accept");
        if ("XMLHttpRequest".equals(request.getHeader("X-Requested-With"))
                || (accept != null && accept.contains("application/json"))) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.setContentType("application/json;charset=utf-8");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write("{\"success\":false,\"code\":\"RSA_DECRYPT_FAILED\",\"message\":\"密码加密校验失败，请刷新页面后重试\"}");
        } else {
            boolean mobile = com.doubledimple.ociserver.utils.DesktopUtils.isMobileRequest(request);
            response.sendRedirect((mobile ? "/m/login" : "/login") + "?error=true");
        }
    }

    /**
     * Vue receives a JSON failure; legacy browser forms keep their login redirect.
     */
    private boolean verifyTurnstileIfEnabled(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            TurnstileConfig config = systemConfigService.getTurnstileConfig();
            if (!config.isEnabled()) {
                return true;
            }
            if (StringUtils.isBlank(config.getSecretKey())) {
                return rejectChallenge(request, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            }

            String token = request.getParameter(TURNSTILE_RESPONSE_PARAM);
            if (StringUtils.isBlank(token)) {
                log.warn("Turnstile 验证失败: 未提供 token，IP={}", getClientIpAddress(request));
                return rejectChallenge(request, response, HttpServletResponse.SC_FORBIDDEN);
            }

            boolean verified = callTurnstileApi(token, config.getSecretKey(), getClientIpAddress(request));
            if (!verified) {
                log.warn("Turnstile 验证失败: token 无效，IP={}", getClientIpAddress(request));
                return rejectChallenge(request, response, HttpServletResponse.SC_FORBIDDEN);
            }
        } catch (Exception e) {
            log.error("Turnstile 验证异常，异常类型: {}", e.getClass().getSimpleName());
            return rejectChallenge(request, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
        return true;
    }

    private boolean rejectChallenge(HttpServletRequest request, HttpServletResponse response, int status)
            throws IOException {
        String accept = request.getHeader("Accept");
        if ("XMLHttpRequest".equals(request.getHeader("X-Requested-With"))
                || (accept != null && accept.contains("application/json"))) {
            response.setStatus(status);
            response.setContentType("application/json;charset=utf-8");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write("{\"success\":false,\"code\":\"TURNSTILE_FAILED\",\"message\":\"人机验证失败，请重试\"}");
        } else {
            boolean mobile = com.doubledimple.ociserver.utils.DesktopUtils.isMobileRequest(request);
            response.sendRedirect((mobile ? "/m/login" : "/login") + "?error=true");
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean callTurnstileApi(String token, String secretKey, String remoteIp) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

            MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
            body.add("secret", secretKey);
            body.add("response", token);
            if (StringUtils.isNotBlank(remoteIp) && !"unknown".equals(remoteIp)) {
                body.add("remoteip", remoteIp);
            }

            HttpEntity<MultiValueMap<String, String>> entity = new HttpEntity<>(body, headers);
            ResponseEntity<Map> result = restTemplate.postForEntity(TURNSTILE_VERIFY_URL, entity, Map.class);

            if (result.getBody() != null) {
                Object success = result.getBody().get("success");
                return Boolean.TRUE.equals(success);
            }
        } catch (Exception e) {
            log.error("Turnstile API 调用失败: {}", e.getMessage());
        }
        return false;
    }
}
