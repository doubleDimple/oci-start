package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciSupportService;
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
 * OCI Support Management (CIMS) 官方工单控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/support")
@AuditLog(title = "Oracle 官方工单")
public class OciSupportController extends BaseController {

    @Resource
    private OciSupportService supportService;

    @GetMapping("/overview")
    public ApiResponse getOverview(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String problemType,
            @RequestParam(required = false) String lifecycleState) {
        try {
            return ApiResponse.success(supportService.getOverview(tenantId, problemType, lifecycleState));
        } catch (Exception e) {
            log.warn("查询 Oracle 工单列表失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询工单列表失败"));
        }
    }

    @GetMapping("/detail")
    public ApiResponse getDetail(
            @RequestParam Long tenantId,
            @RequestParam String incidentKey,
            @RequestParam(required = false) String problemType) {
        try {
            return ApiResponse.success(supportService.getIncidentDetail(tenantId, incidentKey, problemType));
        } catch (Exception e) {
            log.warn("查询工单详情失败 key={}: {}", incidentKey, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询工单详情失败"));
        }
    }

    @GetMapping("/categories")
    public ApiResponse listCategories(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String problemType) {
        try {
            return ApiResponse.success(supportService.listCategories(tenantId, problemType));
        } catch (Exception e) {
            log.warn("查询工单分类树失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询工单分类失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse createIncident(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(supportService.createIncident(
                    readLong(body, "tenantId"),
                    readStr(body, "problemType"),
                    readStr(body, "severity"),
                    readStr(body, "title"),
                    readStr(body, "description"),
                    readStr(body, "categoryKey"),
                    readStr(body, "subCategoryKey"),
                    readStr(body, "issueTypeKey")
            ));
        } catch (Exception e) {
            log.warn("创建 Oracle 工单失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建工单失败"));
        }
    }

    @PostMapping("/comment")
    public ApiResponse updateIncident(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(supportService.updateIncident(
                    readLong(body, "tenantId"),
                    readStr(body, "incidentKey"),
                    readStr(body, "problemType"),
                    readStr(body, "actionType"),
                    readStr(body, "comments")
            ));
        } catch (Exception e) {
            log.warn("更新 Oracle 工单失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "回复/更新工单失败"));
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
