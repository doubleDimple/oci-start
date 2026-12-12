package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciEventsService;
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
 * OCI Events 云事件规则管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/events")
@AuditLog(title = "云事件规则")
public class OciEventsController extends BaseController {

    @Resource
    private OciEventsService eventsService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(eventsService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询云事件规则失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询云事件规则失败"));
        }
    }

    @PostMapping("/rule/create")
    public ApiResponse createRule(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(eventsService.createRule(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "description"),
                    readStr(body, "templateKey"),
                    readStr(body, "condition"),
                    readStr(body, "topicId"),
                    readBool(body, "isEnabled")
            ));
        } catch (Exception e) {
            log.warn("创建云事件规则失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建云事件规则失败"));
        }
    }

    @PostMapping("/rule/toggle")
    public ApiResponse toggleRule(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(eventsService.toggleRule(
                    readLong(body, "tenantId"),
                    readStr(body, "ruleId"),
                    readBool(body, "isEnabled")
            ));
        } catch (Exception e) {
            log.warn("切换云事件规则状态失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新规则状态失败"));
        }
    }

    @PostMapping("/rule/delete")
    public ApiResponse deleteRule(@RequestBody Map<String, Object> body) {
        try {
            eventsService.deleteRule(readLong(body, "tenantId"), readStr(body, "ruleId"));
            return ApiResponse.success("已删除云事件规则");
        } catch (Exception e) {
            log.warn("删除云事件规则失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除云事件规则失败"));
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

    private static Boolean readBool(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
