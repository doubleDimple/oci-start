package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciCloudGuardService;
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
 * OCI Cloud Guard 云安全态势巡检控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/cloud-guard")
@AuditLog(title = "云安全态势")
public class OciCloudGuardController extends BaseController {

    @Resource
    private OciCloudGuardService cloudGuardService;

    @GetMapping("/overview")
    public ApiResponse getOverview(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String riskLevel,
            @RequestParam(required = false) String lifecycleDetail) {
        try {
            return ApiResponse.success(cloudGuardService.getOverview(tenantId, riskLevel, lifecycleDetail));
        } catch (Exception e) {
            log.warn("查询 Cloud Guard 总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 Cloud Guard 安全态势失败"));
        }
    }

    @GetMapping("/problem")
    public ApiResponse getProblemDetail(@RequestParam Long tenantId, @RequestParam String problemId) {
        try {
            return ApiResponse.success(cloudGuardService.getProblemDetail(tenantId, problemId));
        } catch (Exception e) {
            log.warn("查询 Cloud Guard 风险详情失败 problemId={}: {}", problemId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询安全风险详情失败"));
        }
    }

    @PostMapping("/problem/status")
    public ApiResponse updateProblemStatus(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(cloudGuardService.updateProblemStatus(
                    readLong(body, "tenantId"),
                    readStr(body, "problemId"),
                    readStr(body, "status"),
                    readStr(body, "comment")
            ));
        } catch (Exception e) {
            log.warn("更新 Cloud Guard 风险状态失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新安全风险状态失败"));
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
