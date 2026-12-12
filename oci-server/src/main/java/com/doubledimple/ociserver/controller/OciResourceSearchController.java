package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciResourceSearchService;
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
 * OCI 全局资源检索与闲置/孤儿资源巡检 (Resource Search API) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/resource-search")
@AuditLog(title = "全局资源巡检")
public class OciResourceSearchController extends BaseController {

    @Resource
    private OciResourceSearchService resourceSearchService;

    @GetMapping("/audit")
    public ApiResponse auditResources(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(resourceSearchService.auditResources(tenantId));
        } catch (Exception e) {
            log.warn("全局资源巡检失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "全局资源巡检失败"));
        }
    }

    @PostMapping("/query")
    public ApiResponse queryResources(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(resourceSearchService.searchResources(
                    readLong(body, "tenantId"),
                    readStr(body, "mode"),
                    readStr(body, "keyword"),
                    readStr(body, "resourceType"),
                    readStr(body, "lifecycleState"),
                    readStr(body, "customQuery"),
                    readInt(body, "limit"),
                    readStr(body, "page")
            ));
        } catch (Exception e) {
            log.warn("全局资源检索失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "全局资源检索失败"));
        }
    }

    @GetMapping("/types")
    public ApiResponse listResourceTypes(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(resourceSearchService.listResourceTypes(tenantId));
        } catch (Exception e) {
            log.warn("查询可搜索资源类型失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询资源类型列表失败"));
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
