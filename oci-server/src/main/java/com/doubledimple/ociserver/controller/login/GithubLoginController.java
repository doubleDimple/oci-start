package com.doubledimple.ociserver.controller.login;

import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.ocicommon.enums.LoginTypeEnum;
import com.doubledimple.ociserver.controller.BaseController;
import com.doubledimple.ociserver.pojo.request.GithubConfig;
import com.doubledimple.ociserver.pojo.request.GithubUser;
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
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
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
import java.util.HashMap;
import java.util.Map;

import static com.doubledimple.ociserver.utils.DesktopUtils.isMobileRequest;

/**
 * GitHub OAuth2 登录控制器（使用绑定 HttpSession 的一次性 State 防止 OAuth Login CSRF）
 */
@Controller
@Slf4j
public class GithubLoginController extends BaseController {

    private static final String SESSION_OAUTH_STATE = "oauth.github.state";
    private static final long STATE_TTL_MS = 5 * 60 * 1000L;

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    private LoginUserService loginUserService;

    @Resource
    private LoginFailureGuard loginFailureGuard;
    @Resource
    private GlobalLoginGuard globalLoginGuard;
    @Resource
    private LoginTenancyGateService loginTenancyGateService;
    @Resource
    private RestTemplate restTemplate;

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
     * 获取 GitHub 登录授权 URL
     */
    @GetMapping("/api/github/login/url")
    @ResponseBody
    public ResponseEntity<String> getGithubLoginUrl(
            @RequestParam(name = "remember-me", required = false) String rememberMe,
            HttpServletRequest request) {
        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            loginFailureGuard.assertNotSecurityQuestionLocked(clientIp);
            if (loginTenancyGateService != null && !loginTenancyGateService.isSessionVerified(request)) {
                loginFailureGuard.tenancyGateBlocked(clientIp, "GET /api/github/login/url");
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .cacheControl(CacheControl.noStore()).body("请先完成云账户（租户）名称校验");
            }
            GithubConfig config = systemConfigService.getGithubConfig();
            if (!config.isEnabled()) {
                return ResponseEntity.badRequest().body("GitHub登录未启用");
            }
            boolean isRememberMe = parseRememberMe(rememberMe);
            String state = generateStateToken();
            HttpSession session = request.getSession(true);
            session.setAttribute(SESSION_OAUTH_STATE,
                    new StateInfo(state, System.currentTimeMillis() + STATE_TTL_MS, isRememberMe));
            log.info("Generated GitHub login state, rememberMe={}", isRememberMe);
            String url = String.format(
                    "https://github.com/login/oauth/authorize?client_id=%s&redirect_uri=%s&scope=read:user&state=%s",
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
            log.error("获取GitHub登录URL失败", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("获取GitHub登录URL失败");
        }
    }

    /**
     * GitHub 登录回调处理
     */
    @GetMapping("/api/github/callback")
    public void githubCallback(@RequestParam String code,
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
                log.warn("非法 GitHub 登录回调：会话 State 缺失或不匹配");
                throw new RuntimeException("请求无效或页面已过期，请刷新后重试");
            }
            if (System.currentTimeMillis() > stateInfo.expireTime) {
                throw new RuntimeException("登录请求已超时，请重新登录");
            }

            GithubConfig config = systemConfigService.getGithubConfig();
            if (!config.isEnabled()) {
                throw new RuntimeException("GitHub登录未启用");
            }
            String accessToken = getGithubAccessToken(code, config);
            GithubUser githubUser = getGithubUser(accessToken);
            if (githubUser == null || githubUser.getId() == null
                    || StringUtils.isBlank(config.getGithubId())
                    || !config.getGithubId().trim().equals(String.valueOf(githubUser.getId()))) {
                throw new RuntimeException("未授权的GitHub账号 (ID不匹配)");
            }

            LoginUser localUser = loginUserService.registerThirdPartyUser(
                    String.valueOf(githubUser.getId()),
                    githubUser.getLogin(),
                    LoginTypeEnum.GITHUB
            );

            boolean[] sessionAttempted = {false};
            loginFailureGuard.withLoginLock(clientIp, () -> globalLoginGuard.completeLogin(() -> {
                loginFailureGuard.loginSucceededInCurrentTransaction(clientIp);
                sessionAttempted[0] = true;
                StpUtil.login(localUser.getUsername(), stateInfo.rememberMe);
            }, () -> { if (sessionAttempted[0]) StpUtil.logout(); }));
            if (loginTenancyGateService != null) {
                loginTenancyGateService.clearSession(request);
            }
            log.info("GitHub login success, user={}, rememberMe={}", loginUserService.resolveLogDisplayName(localUser), stateInfo.rememberMe);

            String redirectUrl = isMobileRequest(request) ? "/m/tenants" : "/index";
            response.sendRedirect(redirectUrl);

        } catch (GlobalLoginGuard.LoginGuardException e) {
            String loginUrl = isMobileRequest(request) ? "/m/login" : "/login";
            response.sendRedirect(loginUrl + "?error=" + URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8.name()));
        } catch (IpBannedException | SecurityQuestionRequiredException e) {
            throw e;
        } catch (Exception e) {
            log.error("GitHub Login fail", e);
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

    private String getGithubAccessToken(String code, GithubConfig config) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, String> requestBody = new HashMap<>();
        requestBody.put("client_id", config.getClientId());
        requestBody.put("client_secret", config.getClientSecret());
        requestBody.put("code", code);

        HttpEntity<Map<String, String>> request = new HttpEntity<>(requestBody, headers);
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "https://github.com/login/oauth/access_token",
                request,
                Map.class
        );
        if (response.getBody() != null && response.getBody().containsKey("access_token")) {
            return (String) response.getBody().get("access_token");
        } else {
            throw new RuntimeException("无法获取 GitHub Access Token");
        }
    }

    private GithubUser getGithubUser(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);

        HttpEntity<String> request = new HttpEntity<>(headers);

        ResponseEntity<GithubUser> response = restTemplate.exchange(
                "https://api.github.com/user",
                HttpMethod.GET,
                request,
                GithubUser.class
        );

        return response.getBody();
    }
}
