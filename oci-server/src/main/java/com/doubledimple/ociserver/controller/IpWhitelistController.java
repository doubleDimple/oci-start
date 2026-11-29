package com.doubledimple.ociserver.controller;

import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.config.security.ClientIpResolver;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import com.doubledimple.ociserver.config.security.IpWhitelistService.MatchResult;
import com.doubledimple.ociserver.config.security.IpWhitelistService.WhitelistEntry;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Authenticated REST endpoints for managing the port-level stealth IP whitelist.
 */
@Slf4j
@RestController
@RequestMapping("/api/settings/ip-whitelist")
@AuditLog(title = "IP访问白名单", saveResponse = false)
public class IpWhitelistController {

    @Autowired
    private IpWhitelistService ipWhitelistService;

    @Autowired
    private ClientIpResolver clientIpResolver;

    @Data
    public static class SaveRequest {
        private boolean enabled;
        private boolean allowLoopback = false;
        private List<WhitelistEntry> entries;
    }

    @Data
    public static class TestRequest {
        private String ip;
        private Boolean allowLoopback;
        private List<WhitelistEntry> entries;
    }

    /** Lightweight status summary used by the Security Hardening Onboarding checklist. */
    @AuditLog(ignore = true)
    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary(HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-store");
        return okBody(ipWhitelistService.getSummary());
    }

    /** Full IP whitelist settings view including the caller's resolved client IP. */
    @AuditLog(ignore = true)
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-store");
        SystemSettingsApiController.guardSecurityWrite(httpRequest);
        String clientIp = clientIpResolver.resolve(httpRequest);
        Map<String, Object> view = ipWhitelistService.getStatusView(clientIp);
        view.put("serverPort", resolveListeningPort(httpRequest));
        return okBody(view);
    }

    /** Persist and immediately apply IP whitelist rules (with server-side anti-lockout verification). */
    @AuditLog(title = "保存 IP 访问白名单", saveResponse = false)
    @PostMapping("/save")
    public ResponseEntity<Map<String, Object>> save(
            @RequestBody(required = false) SaveRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-store");
        SystemSettingsApiController.guardSecurityWrite(httpRequest);
        if (request == null) {
            return errorBody(400, "请求体不能为空");
        }
        String clientIp = clientIpResolver.resolve(httpRequest);
        try {
            Map<String, Object> saved = ipWhitelistService.saveConfig(
                    request.isEnabled(),
                    request.isAllowLoopback(),
                    request.getEntries(),
                    clientIp);
            saved.put("serverPort", resolveListeningPort(httpRequest));
            return okBody(saved);
        } catch (IllegalArgumentException e) {
            return errorBody(400, e.getMessage());
        } catch (Exception e) {
            log.error("[IpWhitelist] 保存 IP 访问白名单失败: {}", e.getMessage(), e);
            return errorBody(500, "保存 IP 白名单配置失败: " + e.getMessage());
        }
    }

    /** Dry-run IP match tester against either an unsaved draft or the live rule set. */
    @AuditLog(ignore = true)
    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> test(
            @RequestBody(required = false) TestRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-store");
        SystemSettingsApiController.guardSecurityWrite(httpRequest);
        if (request == null || request.getIp() == null || request.getIp().trim().isEmpty()) {
            return errorBody(400, "请输入需要检测的 IP 地址");
        }
        String candidateIp = request.getIp().trim();
        if (IpWhitelistService.parseIpLiteral(candidateIp) == null) {
            return errorBody(400, "无效的 IP 地址格式: " + candidateIp);
        }
        try {
            MatchResult result = request.getEntries() != null
                    ? ipWhitelistService.simulateDraft(
                            candidateIp,
                            Boolean.TRUE.equals(request.getAllowLoopback()),
                            request.getEntries())
                    : ipWhitelistService.evaluate(candidateIp, true);
            return okBody(result.toMap());
        } catch (IllegalArgumentException e) {
            return errorBody(400, e.getMessage());
        } catch (Exception e) {
            log.error("[IpWhitelist] 测试 IP 命中失败: {}", e.getMessage(), e);
            return errorBody(500, "测试失败: " + e.getMessage());
        }
    }

    private static int resolveListeningPort(HttpServletRequest request) {
        if (request != null) {
            int localPort = request.getLocalPort();
            if (localPort > 0) {
                return localPort;
            }
            int serverPort = request.getServerPort();
            if (serverPort > 0) {
                return serverPort;
            }
        }
        return 0;
    }

    private static ResponseEntity<Map<String, Object>> okBody(Object data) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> errorBody(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("success", false);
        body.put("message", message);
        return ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .body(body);
    }
}
