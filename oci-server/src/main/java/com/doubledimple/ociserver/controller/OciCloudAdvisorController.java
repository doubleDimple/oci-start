package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciCloudAdvisorService;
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
 * OCI Cloud Advisor (Optimizer API) 官方云优化顾问控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/advisor")
@AuditLog(title = "云优化顾问")
public class OciCloudAdvisorController extends BaseController {

    @Resource
    private OciCloudAdvisorService advisorService;

    @GetMapping("/overview")
    public ApiResponse getOverview(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String status) {
        try {
            return ApiResponse.success(advisorService.getOverview(tenantId, status));
        } catch (Exception e) {
            log.warn("查询 Cloud Advisor 优化建议失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 Cloud Advisor 优化建议失败"));
        }
    }

    @GetMapping("/actions")
    public ApiResponse listResourceActions(
            @RequestParam Long tenantId,
            @RequestParam String recommendationId,
            @RequestParam(required = false) String status) {
        try {
            return ApiResponse.success(advisorService.listResourceActions(tenantId, recommendationId, status));
        } catch (Exception e) {
            log.warn("查询优化建议受影响资源失败 recommendationId={}: {}", recommendationId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询受影响资源清单失败"));
        }
    }

    @PostMapping("/recommendation/status")
    public ApiResponse updateRecommendationStatus(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(advisorService.updateRecommendationStatus(
                    readLong(body, "tenantId"),
                    readStr(body, "recommendationId"),
                    readStr(body, "status"),
                    readInt(body, "postponeDays")
            ));
        } catch (Exception e) {
            log.warn("更新优化建议状态失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新优化建议状态失败"));
        }
    }

    @PostMapping("/action/status")
    public ApiResponse updateResourceActionStatus(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(advisorService.updateResourceActionStatus(
                    readLong(body, "tenantId"),
                    readStr(body, "resourceActionId"),
                    readStr(body, "status"),
                    readInt(body, "postponeDays")
            ));
        } catch (Exception e) {
            log.warn("更新资源建议状态失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新资源建议状态失败"));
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

    private static Integer readInt(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).intValue();
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : Integer.parseInt(s);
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
