package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciOnsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.Map;

/**
 * OCI Notifications (ONS) 通知主题与订阅管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/ons")
@AuditLog(title = "通知主题管理")
public class OciOnsController extends BaseController {

    @Resource
    private OciOnsService onsService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(onsService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询 ONS 通知主题失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 ONS 通知主题失败"));
        }
    }

    @PostMapping("/topic/create")
    public ApiResponse createTopic(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(onsService.createTopic(
                    readLong(body, "tenantId"),
                    readStr(body, "name"),
                    readStr(body, "description")
            ));
        } catch (Exception e) {
            log.warn("创建 ONS Topic 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建通知主题失败"));
        }
    }

    @PostMapping("/topic/delete")
    public ApiResponse deleteTopic(@RequestBody Map<String, Object> body) {
        try {
            onsService.deleteTopic(readLong(body, "tenantId"), readStr(body, "topicId"));
            return ApiResponse.success("已删除通知主题");
        } catch (Exception e) {
            log.warn("删除 ONS Topic 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除通知主题失败"));
        }
    }

    @PostMapping("/subscription/create")
    public ApiResponse createSubscription(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(onsService.createSubscription(
                    readLong(body, "tenantId"),
                    readStr(body, "topicId"),
                    readStr(body, "protocol"),
                    readStr(body, "endpoint")
            ));
        } catch (Exception e) {
            log.warn("创建 ONS 订阅失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建订阅失败"));
        }
    }

    @PostMapping("/subscription/resend")
    public ApiResponse resendConfirmation(@RequestBody Map<String, Object> body) {
        try {
            onsService.resendConfirmation(readLong(body, "tenantId"), readStr(body, "subscriptionId"));
            return ApiResponse.success("已重新发送订阅确认");
        } catch (Exception e) {
            log.warn("重发 ONS 订阅确认失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "重发确认失败"));
        }
    }

    @PostMapping("/subscription/delete")
    public ApiResponse deleteSubscription(@RequestBody Map<String, Object> body) {
        try {
            onsService.deleteSubscription(readLong(body, "tenantId"), readStr(body, "subscriptionId"));
            return ApiResponse.success("已删除订阅");
        } catch (Exception e) {
            log.warn("删除 ONS 订阅失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除订阅失败"));
        }
    }

    @PostMapping("/topic/publish")
    public ApiResponse publishMessage(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(onsService.publishMessage(
                    readLong(body, "tenantId"),
                    readStr(body, "topicId"),
                    readStr(body, "title"),
                    readStr(body, "body")
            ));
        } catch (Exception e) {
            log.warn("发送 ONS 测试消息失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "发送测试通知失败"));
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

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
