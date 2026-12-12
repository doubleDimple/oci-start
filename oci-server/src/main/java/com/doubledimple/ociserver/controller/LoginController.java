package com.doubledimple.ociserver.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.doubledimple.ocicommon.utils.RsaUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.doubledimple.ociserver.pojo.request.MfaConfig;
import com.doubledimple.ociserver.pojo.request.TurnstileConfig;
import com.doubledimple.ociserver.service.VerifyService;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.login.LoginUserService;
import com.doubledimple.ociserver.service.login.LoginFailureGuard;
import com.doubledimple.ociserver.service.login.GlobalLoginGuard;
import com.doubledimple.ociserver.service.login.LoginTenancyGateService;
import com.doubledimple.ociserver.service.security.ExportVerificationGuard;
import com.doubledimple.ociserver.config.annotations.CheckIpBan;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException;
import com.doubledimple.ociserver.service.LoginAttemptService;
import com.doubledimple.ociserver.service.mfa.OTPService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.util.WebUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;

import com.doubledimple.ociserver.config.annotations.AuditLog;

import static com.doubledimple.ocicommon.constant.Constants.RSA_PRIVATE_KEY;
import static com.doubledimple.ocicommon.constant.Constants.RSA_PUBLIC_KEY;
import static com.doubledimple.ociserver.utils.DesktopUtils.isMobileRequest;

@Controller
@Slf4j
@AuditLog(title = "登录认证")
@CheckIpBan
public class LoginController {

    @Resource
    private LoginUserService loginUserService;

    @Resource
    private LoginFailureGuard loginFailureGuard;

    @Resource
    private ExportVerificationGuard exportVerificationGuard;

    @Resource
    private GlobalLoginGuard globalLoginGuard;

    @Resource
    private LoginTenancyGateService loginTenancyGateService;

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    private VerifyService verifyService;

    @Resource
    private OTPService otpService;

    @Resource
    private ObjectMapper objectMapper;

    /** Public configuration for the Vue login page. Private credentials stay in the session. */
    @RequestMapping(value = "/api/auth/bootstrap", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> bootstrap(HttpServletRequest request) {
        try {
            GlobalLoginGuard.LoginStatus loginStatus = globalLoginGuard.status();
            HttpSession session = request.getSession();
            String publicKey;
            // Reloads and concurrent tabs must keep the key used by in-flight login requests.
            synchronized (WebUtils.getSessionMutex(session)) {
                publicKey = (String) session.getAttribute(RSA_PUBLIC_KEY);
                if (!StringUtils.hasText(publicKey) || session.getAttribute(RSA_PRIVATE_KEY) == null) {
                    KeyPair keyPair = RsaUtils.generateKeyPair();
                    publicKey = RsaUtils.getPublicKeyString(keyPair);
                    session.setAttribute(RSA_PRIVATE_KEY, RsaUtils.getPrivateKeyString(keyPair));
                    session.setAttribute(RSA_PUBLIC_KEY, publicKey);
                }
            }
            boolean tenancyGateEnabled = loginTenancyGateService.isGateEnabled();
            boolean tenancyVerified = !tenancyGateEnabled || loginTenancyGateService.isSessionVerified(request);
            boolean revealAuthMethods = !tenancyGateEnabled || tenancyVerified;
            LoginAttemptService.SecurityQuestionStatus questionStatus = loginFailureGuard.securityQuestionStatus(request);
            boolean securityQuestionRequired = questionStatus != null && questionStatus.isRequired();
            TurnstileConfig turnstile = systemConfigService.getTurnstileConfig();
            MfaConfig mfa = systemConfigService.getMfaConfig();
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("authenticated", StpUtil.isLogin());
            config.put("siteLogoName", systemConfigService.getSiteLogoName());
            config.put("publicKey", publicKey);
            config.put("allowRegister", !loginUserService.existsAnyUser());
            config.put("githubEnabled", revealAuthMethods && systemConfigService.getGithubConfig().isEnabled());
            config.put("googleEnabled", revealAuthMethods && systemConfigService.getGoogleConfig().isEnabled());
            config.put("turnstileEnabled", revealAuthMethods && turnstile.isEnabled());
            config.put("turnstileSiteKey", revealAuthMethods && turnstile.isEnabled() ? turnstile.getSiteKey() : "");
            config.put("messageEnabled", revealAuthMethods && verifyService.isMessageEnabled());
            config.put("mfaEnabled", revealAuthMethods && mfa != null && mfa.isEnabled());
            config.put("locale", LocaleContextHolder.getLocale().toLanguageTag());
            config.put("loginBlocked", loginStatus.isBlocked());
            config.put("loginBlockedUntil", null);
            config.put("loginBlockedMessage", loginStatus.getMessage());
            config.put("tenancyGateEnabled", tenancyGateEnabled);
            config.put("tenancyVerified", tenancyVerified);
            config.put("verifiedTenancyName", tenancyGateEnabled && tenancyVerified ? loginTenancyGateService.getVerifiedTenancyDisplay(request) : "");
            config.put("securityQuestionRequired", securityQuestionRequired);
            config.put("securityQuestion", securityQuestionRequired ? questionStatus.getQuestion() : "");
            config.put("securityQuestionRemainingAttempts", securityQuestionRequired ? questionStatus.getRemainingAttempts() : 0);
            config.put("securityQuestionMaxAttempts", securityQuestionRequired ? questionStatus.getMaxAttempts() : 0);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(config);
        } catch (Exception e) {
            log.error("登录页面初始化失败", e);
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                    .body(Collections.singletonMap("message", "登录初始化失败，请重试"));
        }
    }

    /** 第一步：校验登录云账户（租户）名称（后台未配置时直接放行） */
    @RequestMapping(value = "/api/auth/verify-tenancy", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> verifyTenancy(
            @RequestBody(required = false) Map<String, String> body,
            HttpServletRequest request) {
        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            loginFailureGuard.assertNotSecurityQuestionLocked(clientIp);
            if (!loginTenancyGateService.isGateEnabled()) {
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("success", true);
                ok.put("verified", true);
                ok.put("tenancyName", "");
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ok);
            }
            String candidate = body != null ? body.get("tenancyName") : request.getParameter("tenancyName");
            if (!StringUtils.hasText(candidate)) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("success", false);
                err.put("message", "请输入云账户（租户）名称");
                return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(err);
            }
            if (!loginTenancyGateService.verifyAndMarkSession(request, candidate)) {
                loginFailureGuard.tenancyFailed(clientIp, candidate);
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("success", false);
                err.put("message", "云账户（租户）名称无效，请核对后重试");
                return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(err);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("success", true);
            ok.put("verified", true);
            ok.put("tenancyName", loginTenancyGateService.getVerifiedTenancyDisplay(request));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ok);
        } catch (GlobalLoginGuard.LoginGuardException e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("message", e.getMessage());
            error.put("loginBlocked", e.isBlocked());
            error.put("loginBlockedUntil", null);
            return ResponseEntity.status(e.isBlocked() ? 403 : 503).cacheControl(CacheControl.noStore()).body(error);
        } catch (IpBannedException | SecurityQuestionRequiredException e) {
            throw e;
        } catch (Exception e) {
            log.warn("云账户租户门禁校验异常，异常类型：{}", e.getClass().getSimpleName());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("message", "云账户校验失败，请重试");
            return ResponseEntity.status(500).cacheControl(CacheControl.noStore()).body(err);
        }
    }

    /** 校验自定义安全问题答案，回答正确后解除当前来源 IP 的安全问题锁定 */
    @RequestMapping(value = "/api/auth/verify-security-question", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> verifySecurityQuestion(
            @RequestBody(required = false) Map<String, String> body,
            HttpServletRequest request) {
        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            String answer = body != null ? body.get("answer") : request.getParameter("answer");
            if (!StringUtils.hasText(answer)) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("success", false);
                err.put("unlocked", false);
                err.put("message", "请输入自定义安全问题答案");
                return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(err);
            }
            LoginAttemptService.SecurityQuestionVerifyResult result = loginFailureGuard.verifySecurityQuestion(clientIp, answer);
            if (result.isUnlocked()) {
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("success", true);
                ok.put("unlocked", true);
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ok);
            }
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("unlocked", false);
            err.put("remainingAttempts", result.getRemainingAttempts());
            err.put("maxAttempts", result.getThreshold());
            err.put("message", "安全问题答案错误，还剩 " + result.getRemainingAttempts() + " 次机会");
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(err);
        } catch (GlobalLoginGuard.LoginGuardException e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("message", e.getMessage());
            error.put("loginBlocked", e.isBlocked());
            error.put("loginBlockedUntil", null);
            return ResponseEntity.status(e.isBlocked() ? 403 : 503).cacheControl(CacheControl.noStore()).body(error);
        } catch (IpBannedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("自定义安全问题校验异常，异常类型：{}", e.getClass().getSimpleName());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("unlocked", false);
            err.put("message", "安全问题校验失败，请重试");
            return ResponseEntity.status(500).cacheControl(CacheControl.noStore()).body(err);
        }
    }

    /** 清除当前会话的租户门禁状态（供登录页切换租户） */
    @RequestMapping(value = "/api/auth/reset-tenancy", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resetTenancy(HttpServletRequest request) {
        loginTenancyGateService.clearSession(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Collections.singletonMap("success", Boolean.TRUE));
    }

    @RequestMapping(value = "/perform_login", method = RequestMethod.POST)
    public void performLogin(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String username = request.getParameter("username");
        String password = request.getParameter("password");
        String rememberMeParam = request.getParameter("remember-me");
        boolean rememberMe = "on".equals(rememberMeParam) || "true".equals(rememberMeParam) || "1".equals(rememberMeParam);

        String xRequestedWith = request.getHeader("X-Requested-With");
        String accept = request.getHeader("Accept");
        boolean isAjax = "XMLHttpRequest".equals(xRequestedWith) || (accept != null && accept.contains("application/json"));
        boolean mobile = isMobileRequest(request);

        try {
            globalLoginGuard.assertAllowed();
            String clientIp = loginFailureGuard.assertAllowed(request);
            loginFailureGuard.assertNotSecurityQuestionLocked(clientIp);
            if (!loginTenancyGateService.isSessionVerified(request)) {
                loginFailureGuard.tenancyGateBlocked(clientIp, "POST /perform_login");
                redirectError(response, request, isAjax, mobile, "请先完成云账户（租户）名称校验");
                return;
            }
            if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) {
                redirectError(response, request, isAjax, mobile, "用户名或密码不能为空");
                return;
            }

            // 验证用户名密码
            com.doubledimple.dao.entity.LoginUser user;
            try {
                user = loginUserService.validateCredentials(username, password);
            } catch (LoginUserService.CredentialValidationException e) {
                GlobalLoginGuard.LoginGuardException globalFailure = null;
                try {
                    globalLoginGuard.recordCredentialFailure();
                } catch (GlobalLoginGuard.LoginGuardException failure) {
                    globalFailure = failure;
                }
                if (!e.isUnknownUsername()) {
                    try {
                        exportVerificationGuard.recordPasswordFailure(username);
                    } catch (RuntimeException failure) {
                        // Never expose storage errors, or replace the existing generic credential rejection.
                        log.warn("登录密码错误的导出限制记录未完成，异常类型：{}", failure.getClass().getSimpleName());
                    }
                }
                try {
                    loginFailureGuard.failed(clientIp, username, e.isUnknownUsername());
                } catch (IpBannedException | SecurityQuestionRequiredException failure) {
                    if (globalFailure != null) throw globalFailure;
                    throw failure;
                }
                if (globalFailure != null) throw globalFailure;
                throw e;
            }

            // 验证额外因子（MFA / 消息验证码）
            String factorError = validateAdditionalFactors(request, username);
            if (factorError != null) {
                boolean factorSubmitted = StringUtils.hasText(request.getParameter("verificationCode"))
                        || StringUtils.hasText(request.getParameter("mfaCode"));
                GlobalLoginGuard.LoginGuardException globalFailure = null;
                if (factorSubmitted) {
                    try {
                        globalLoginGuard.recordCredentialFailure();
                    } catch (GlobalLoginGuard.LoginGuardException failure) {
                        globalFailure = failure;
                    }
                }
                try {
                    loginFailureGuard.failed(clientIp, username, false);
                } catch (IpBannedException | SecurityQuestionRequiredException failure) {
                    if (globalFailure != null) throw globalFailure;
                    throw failure;
                }
                if (globalFailure != null) throw globalFailure;
                redirectError(response, request, isAjax, mobile, factorError);
                return;
            }

            // 登录成功，写入 Sa-Token session
            boolean[] sessionAttempted = {false};
            loginFailureGuard.withLoginLock(clientIp, () -> globalLoginGuard.completeLogin(() -> {
                // Only a complete login clears failures; a concurrent ban still wins.
                loginFailureGuard.loginSucceededInCurrentTransaction(clientIp);
                sessionAttempted[0] = true;
                StpUtil.login(user.getUsername(), rememberMe);
            }, () -> { if (sessionAttempted[0]) StpUtil.logout(); }));
            log.info("用户 [{}] 登录成功，rememberMe={}", loginUserService.resolveLogDisplayName(user), rememberMe);

            // 登录成功后清除 RSA 密钥与租户门禁会话标记，防止重复使用
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(RSA_PRIVATE_KEY);
                session.removeAttribute(RSA_PUBLIC_KEY);
            }
            loginTenancyGateService.clearSession(request);

            String targetUrl = mobile ? "/m/tenants" : "/index";
            if (isAjax) {
                response.setContentType("application/json;charset=utf-8");
                response.getWriter().write("{\"success\":true,\"redirectUrl\":\"" + targetUrl + "\"}");
            } else {
                response.sendRedirect(targetUrl);
            }
        } catch (GlobalLoginGuard.LoginGuardException e) {
            response.setHeader("Cache-Control", "no-store");
            if (isAjax) {
                response.setContentType("application/json;charset=utf-8");
                response.setStatus(e.isBlocked() ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("success", false);
                error.put("message", e.getMessage());
                error.put("loginBlocked", e.isBlocked());
                error.put("loginBlockedUntil", null);
                objectMapper.writeValue(response.getWriter(), error);
            } else {
                redirectError(response, request, false, mobile, e.getMessage());
            }
        } catch (IpBannedException | SecurityQuestionRequiredException e) {
            throw e;
        } catch (Exception e) {
            log.warn("登录失败，异常类型：{}", e.getClass().getSimpleName());
            redirectError(response, request, isAjax, mobile, e.getMessage());
        }
    }

    private String validateAdditionalFactors(HttpServletRequest request, String username) {
        boolean messageEnabled = verifyService.isMessageEnabled();
        MfaConfig mfaConfig = systemConfigService.getMfaConfig();
        boolean mfaEnabled = mfaConfig != null && mfaConfig.isEnabled();

        if (!messageEnabled && !mfaEnabled) {
            return null;
        }

        String verificationCode = request.getParameter("verificationCode");
        String mfaCode = request.getParameter("mfaCode");

        if (messageEnabled && StringUtils.hasText(verificationCode)) {
            try {
                verifyService.checkCodeForLogin(username, verificationCode);
                return null;
            } catch (Exception e) {
                log.warn("消息验证码验证失败，异常类型：{}", e.getClass().getSimpleName());
            }
        }

        if (mfaEnabled && StringUtils.hasText(mfaCode)) {
            try {
                if (otpService.verifyMfaCode(mfaCode)) {
                    return null;
                }
            } catch (Exception e) {
                log.warn("MFA验证码验证失败，异常类型：{}", e.getClass().getSimpleName());
            }
        }

        if (messageEnabled && mfaEnabled) {
            if (!StringUtils.hasText(verificationCode) && !StringUtils.hasText(mfaCode)) {
                return "请提供消息验证码或MFA验证码";
            }
            return "验证码错误，请检查消息验证码或MFA验证码";
        } else if (messageEnabled) {
            return StringUtils.hasText(verificationCode) ? "消息验证码错误" : "请提供消息验证码";
        } else {
            return StringUtils.hasText(mfaCode) ? "MFA验证码错误" : "请提供MFA验证码";
        }
    }

    @RequestMapping(value = "/perform_logout", method = {RequestMethod.POST, RequestMethod.GET})
    @ResponseBody
    public void performLogout(HttpServletRequest request, HttpServletResponse response) throws IOException {
        StpUtil.logout();
        loginTenancyGateService.clearSession(request);
        boolean mobile = isMobileRequest(request);
        String accept = request.getHeader("Accept");
        String xRequestedWith = request.getHeader("X-Requested-With");
        boolean isAjax = "XMLHttpRequest".equals(xRequestedWith) || (accept != null && accept.contains("application/json"));
        if (isAjax) {
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write("{\"success\":true}");
        } else {
            response.sendRedirect(mobile ? "/m/login" : "/login");
        }
    }

    private void redirectError(HttpServletResponse response, HttpServletRequest request,
                               boolean isAjax, boolean mobile, String message) throws IOException {
        if (isAjax) {
            response.setContentType("application/json;charset=utf-8");
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("message", message == null ? "登录失败" : message);
            objectMapper.writeValue(response.getWriter(), error);
        } else {
            String loginUrl = mobile ? "/m/login" : "/login";
            String encoded = URLEncoder.encode(message == null ? "" : message, StandardCharsets.UTF_8.name());
            response.sendRedirect(loginUrl + "?error=" + encoded);
        }
    }
}
