package com.doubledimple.ociserver.controller.login;

import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.ocicommon.enums.LoginTypeEnum;
import com.doubledimple.ociserver.controller.BaseController;
import com.doubledimple.ociserver.pojo.request.GoogleConfig;
import com.doubledimple.ociserver.pojo.request.GoogleUser;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.login.LoginUserService;
import com.doubledimple.ociserver.service.login.LoginFailureGuard;
import com.doubledimple.ociserver.service.login.GlobalLoginGuard;
import com.doubledimple.ociserver.service.login.LoginTenancyGateService;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import cn.dev33.satoken.stp.StpUtil;
import org.springframework.http.HttpEntity;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.client.RestTemplate;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.io.Serializable;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

import static com.doubledimple.ociserver.utils.DesktopUtils.isMobileRequest;

/**
 * Google OAuth2 登录控制器（使用绑定 HttpSession 的一次性 State 防止 OAuth Login CSRF，并强制校验 email_verified）
 */
@Controller
@Slf4j
public class GoogleLoginController extends BaseController {

    private static final String SESSION_OAUTH_STATE = "oauth.google.state";
    private static final long STATE_TTL_MS = 5 * 60 * 1000L;

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    RestTemplate restTemplate;

    @Resource
    LoginUserService loginUserService;

    @Resource
    private LoginFailureGuard loginFailureGuard;
    @Resource
    private GlobalLoginGuard globalLoginGuard;
    @Resource
    private LoginTenancyGateService loginTenancyGateService;

    private final SecureRandom secureRandom = new SecureRandom();

    private static final class StateInfo implements Serializable {
        private static final long serialVersionUID = 1L;
        final String state;
        final long expireTime;
        final boolean rememberMe;

        StateInfo(String state, long expireTime, boolean rememberMe) {
            this.state = state;
            this.expireTime = expireTime;
            this.rememberMe = rememberMe;
        }
    }

    private static boolean parseRememberMe(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        String v = value.trim().toLowerCase();
        return "on".equals(v) || "true".equals(v) || "1".equals(v) || "yes".equals(v);
    }

    /**
     * 获取 Google 登录授权 URL
     */
    @GetMapping("/api/google/login/url")
    @ResponseBody
    public ResponseEntity<String> getGoogleLoginUrl(
            @RequestParam(name = "remember-me", required = false) String rememberMe,
            HttpServletRequest request) {
        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            loginFailureGuard.assertNotSecurityQuestionLocked(clientIp);
            if (loginTenancyGateService != null && !loginTenancyGateService.isSessionVerified(request)) {
                loginFailureGuard.tenancyGateBlocked(clientIp, "GET /api/google/login/url");
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .cacheControl(CacheControl.noStore()).body("请先完成云账户（租户）名称校验");
            }
            GoogleConfig config = systemConfigService.getGoogleConfig();
            if (!config.isEnabled()) {
                return ResponseEntity.badRequest().body("Google Sign-in is not enabled.");
            }

            boolean isRememberMe = parseRememberMe(rememberMe);
            String state = generateStateToken();
            HttpSession session = request.getSession(true);
            session.setAttribute(SESSION_OAUTH_STATE,
                    new StateInfo(state, System.currentTimeMillis() + STATE_TTL_MS, isRememberMe));

            String url = String.format(
                    "https://accounts.google.com/o/oauth2/v2/auth?client_id=%s&redirect_uri=%s&response_type=code&scope=openid%%20email%%20profile&state=%s",
                    URLEncoder.encode(config.getClientId(), StandardCharsets.UTF_8.name()),
                    URLEncoder.encode(config.getRedirectUri(), StandardCharsets.UTF_8.name()),
                    URLEncoder.encode(state, StandardCharsets.UTF_8.name())
            );
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(url);
        } catch (GlobalLoginGuard.LoginGuardException e) {
            return ResponseEntity.status(e.isBlocked() ? HttpStatus.FORBIDDEN : HttpStatus.SERVICE_UNAVAILABLE)
                    .cacheControl(CacheControl.noStore()).body(e.getMessage());
        } catch (IpBannedException | SecurityQuestionRequiredException e) {
            throw e;
        } catch (Exception e) {
            log.error("获取Google登录URL失败", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("获取Google登录URL失败");
        }
    }

    /**
     * Google 登录回调处理
     */
    @GetMapping("/api/google/callback")
    public void googleCallback(@RequestParam String code,
                               @RequestParam String state,
                               HttpServletRequest request,
                               HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            HttpSession session = request.getSession(false);
            StateInfo stateInfo = consumeSessionState(session, state);
            if (stateInfo == null) {
                log.warn("非法 Google 登录回调：会话 State 缺失或不匹配");
                throw new RuntimeException("Invalid request or the page has expired. Please refresh and try again.");
            }
            if (System.currentTimeMillis() > stateInfo.expireTime) {
                throw new RuntimeException("Login request timed out. Please log in again.");
            }
            GoogleConfig config = systemConfigService.getGoogleConfig();
            if (!config.isEnabled()) {
                throw new RuntimeException("Google Sign-in is not enabled.");
            }
            String accessToken = getGoogleAccessToken(code, config);
            GoogleUser googleUser = getGoogleUserInfo(accessToken);

            String allowedEmail = config.getEmail();
            if (StringUtils.isBlank(allowedEmail)) {
                throw new RuntimeException("Access denied: No administrator email has been configured for login.");
            }
            if (googleUser == null || !googleUser.isEmailVerified()) {
                log.warn("拒绝未验证邮箱的 Google 账号登录");
                throw new RuntimeException("Access denied: Google email address is not verified.");
            }
            if (!allowedEmail.trim().equalsIgnoreCase(googleUser.getEmail())) {
                log.warn("非授权 Google 账号尝试登录");
                throw new RuntimeException("Unauthorized Google account");
            }

            String usernamePrefix = googleUser.getName() != null ? googleUser.getName() : googleUser.getEmail().split("@")[0];
            LoginUser localUser = loginUserService.registerThirdPartyUser(
                    googleUser.getEmail(),
                    usernamePrefix,
                    LoginTypeEnum.GOOGLE
            );

            boolean isRememberMe = stateInfo.rememberMe;
            boolean[] sessionAttempted = {false};
            loginFailureGuard.withLoginLock(clientIp, () -> globalLoginGuard.completeLogin(() -> {
                loginFailureGuard.loginSucceededInCurrentTransaction(clientIp);
                sessionAttempted[0] = true;
                StpUtil.login(localUser.getUsername(), isRememberMe);
            }, () -> { if (sessionAttempted[0]) StpUtil.logout(); }));
            if (loginTenancyGateService != null) {
                loginTenancyGateService.clearSession(request);
            }
            log.info("Google login success, user={}, rememberMe={}", loginUserService.resolveLogDisplayName(localUser), isRememberMe);

            String redirectUrl = isMobileRequest(request) ? "/m/tenants" : "/index";
            response.sendRedirect(redirectUrl);

        } catch (GlobalLoginGuard.LoginGuardException e) {
            String loginUrl = isMobileRequest(request) ? "/m/login" : "/login";
            response.sendRedirect(loginUrl + "?error=" + URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8.name()));
        } catch (IpBannedException | SecurityQuestionRequiredException e) {
            throw e;
        } catch (Exception e) {
            log.error("Google Login Fail", e);
            String loginUrl = isMobileRequest(request) ? "/m/login" : "/login";
            response.sendRedirect(loginUrl + "?error=" + URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8.name()));
        }
    }

    private String generateStateToken() {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static StateInfo consumeSessionState(HttpSession session, String providedState) {
        if (session == null || StringUtils.isBlank(providedState)) {
            return null;
        }
        Object storedObj = session.getAttribute(SESSION_OAUTH_STATE);
        session.removeAttribute(SESSION_OAUTH_STATE);
        if (!(storedObj instanceof StateInfo)) {
            return null;
        }
        StateInfo info = (StateInfo) storedObj;
        if (StringUtils.isBlank(info.state)
                || !MessageDigest.isEqual(
                        info.state.getBytes(StandardCharsets.UTF_8),
                        providedState.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        return info;
    }

    /**
     * 换取 Access Token
     */
    private String getGoogleAccessToken(String code, GoogleConfig config) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        MultiValueMap<String, String> map = new LinkedMultiValueMap<>();
        map.add("client_id", config.getClientId());
        map.add("client_secret", config.getClientSecret());
        map.add("code", code);
        map.add("grant_type", "authorization_code");
        map.add("redirect_uri", config.getRedirectUri());

        HttpEntity<MultiValueMap<String, String>> request = new HttpEntity<>(map, headers);
        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(
                    "https://oauth2.googleapis.com/token",
                    request,
                    Map.class
            );
            Map body = response.getBody();
            if (body != null && body.containsKey("access_token")) {
                return (String) body.get("access_token");
            } else {
                throw new RuntimeException("Failed to obtain Google Access Token.");
            }
        } catch (Exception e) {
            log.error("Google Token 交换失败", e);
            throw new RuntimeException("Google authorization failed. Please check your Client Secret or callback URL configuration.");
        }
    }

    /**
     * 获取用户信息
     */
    private GoogleUser getGoogleUserInfo(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        HttpEntity<String> request = new HttpEntity<>(headers);
        try {
            ResponseEntity<GoogleUser> response = restTemplate.exchange(
                    "https://www.googleapis.com/oauth2/v3/userinfo",
                    HttpMethod.GET,
                    request,
                    GoogleUser.class
            );
            return response.getBody();
        } catch (Exception e) {
            log.error("获取 Google 用户信息失败", e);
            throw new RuntimeException("获取用户信息失败");
        }
    }
}
