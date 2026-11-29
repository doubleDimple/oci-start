package com.doubledimple.ociserver.service.login;

import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 登录租户门禁服务（后台配置后自动生效，默认空配置不拦截）。
 * 会话内仅保存当前有效租户名的 SHA-256 摘要，后台改名或清空后既有会话门禁立即失效。
 */
@Service
public class LoginTenancyGateService {

    private static final String SESSION_TENANCY_HASH = "login.tenancy.verified.hash";
    private static final String SESSION_TENANCY_NAME = "login.tenancy.verified.name";
    private static final String SESSION_TENANCY_VERIFIED_AT = "login.tenancy.verified.at";
    private static final long VERIFY_TTL_MILLIS = 10L * 60L * 1000L;

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    private LoginUserService loginUserService;

    public boolean isGateEnabled() {
        String configured = systemConfigService.getLoginTenancyName();
        return StringUtils.isNotBlank(configured) && loginUserService.existsAnyUser();
    }

    public boolean isSessionVerified(HttpServletRequest request) {
        if (!isGateEnabled()) {
            return true;
        }
        if (request == null) {
            return false;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return false;
        }
        Object stored = session.getAttribute(SESSION_TENANCY_HASH);
        Object verifiedAt = session.getAttribute(SESSION_TENANCY_VERIFIED_AT);
        if (!(stored instanceof String) || !(verifiedAt instanceof Long)) {
            return false;
        }
        if (System.currentTimeMillis() - (Long) verifiedAt > VERIFY_TTL_MILLIS) {
            clearSession(request);
            return false;
        }
        String expectedHash = sha256Hex(normalize(systemConfigService.getLoginTenancyName()));
        return constantTimeEquals((String) stored, expectedHash);
    }

    public String getVerifiedTenancyDisplay(HttpServletRequest request) {
        if (!isSessionVerified(request) || request == null) {
            return "";
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return "";
        }
        Object name = session.getAttribute(SESSION_TENANCY_NAME);
        return name instanceof String ? (String) name : "";
    }

    public boolean verifyAndMarkSession(HttpServletRequest request, String candidateName) {
        if (!isGateEnabled()) {
            return true;
        }
        if (request == null || !matchesConfigured(candidateName)) {
            return false;
        }
        String configured = systemConfigService.getLoginTenancyName();
        HttpSession session = request.getSession(true);
        session.setAttribute(SESSION_TENANCY_HASH, sha256Hex(normalize(configured)));
        session.setAttribute(SESSION_TENANCY_NAME, configured);
        session.setAttribute(SESSION_TENANCY_VERIFIED_AT, System.currentTimeMillis());
        return true;
    }

    public boolean verifyRequestOrSession(HttpServletRequest request, String ignoredFallback) {
        return isSessionVerified(request);
    }

    public void clearSession(HttpServletRequest request) {
        if (request == null) {
            return;
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(SESSION_TENANCY_HASH);
            session.removeAttribute(SESSION_TENANCY_NAME);
            session.removeAttribute(SESSION_TENANCY_VERIFIED_AT);
        }
    }

    private boolean matchesConfigured(String candidateName) {
        if (StringUtils.isBlank(candidateName)) {
            return false;
        }
        String configured = systemConfigService.getLoginTenancyName();
        if (StringUtils.isBlank(configured)) {
            return true;
        }
        return constantTimeEquals(sha256Hex(normalize(candidateName)), sha256Hex(normalize(configured)));
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
