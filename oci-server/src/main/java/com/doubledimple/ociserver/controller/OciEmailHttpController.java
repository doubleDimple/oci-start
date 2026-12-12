package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciEmailHttpService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * OCI Email Delivery HTTPS Submission (EmailDataPlane) 免 SMTP 发信控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/email-http")
@AuditLog(title = "HTTPS 邮件投递")
public class OciEmailHttpController extends BaseController {

    @Resource
    private OciEmailHttpService emailHttpService;

    @GetMapping("/senders")
    public ApiResponse listSenders(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(emailHttpService.listApprovedSenders(tenantId));
        } catch (Exception e) {
            log.warn("查询 Email Approved Senders 失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询已批准发件人失败"));
        }
    }

    @PostMapping("/send")
    public ApiResponse sendEmail(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(emailHttpService.submitEmail(
                    readLong(body, "tenantId"),
                    readStr(body, "fromEmail"),
                    readStr(body, "fromName"),
                    readStringList(body, "toEmails"),
                    readStringList(body, "ccEmails"),
                    readStringList(body, "bccEmails"),
                    readStr(body, "subject"),
                    readStr(body, "bodyText"),
                    readStr(body, "bodyHtml"),
                    readStr(body, "replyTo")
            ));
        } catch (Exception e) {
            log.warn("HTTPS 提交邮件失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "提交邮件失败"));
        }
    }

    private static Long readLong(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).longValue();
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }

    private static String readStr(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static List<String> readStringList(Map<String, Object> body, String key) {
        List<String> out = new ArrayList<>();
        if (body == null) return out;
        Object value = body.get(key);
        if (value instanceof Collection) {
            for (Object item : (Collection<?>) value) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } else if (value instanceof String) {
            String raw = ((String) value).trim();
            if (!raw.isEmpty()) {
                out.add(raw);
            }
        }
        return out;
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
