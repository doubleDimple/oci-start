package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciNetworkPathService;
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
 * OCI Network Path Analyzer (VnMonitoring) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/network-path")
@AuditLog(title = "网络路径诊断")
public class OciNetworkPathController extends BaseController {

    @Resource
    private OciNetworkPathService networkPathService;

    @PostMapping("/analyze")
    public ApiResponse analyze(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(networkPathService.runAdhocAnalysis(
                    readLong(body, "tenantId"),
                    readStr(body, "sourceType"),
                    readStr(body, "sourceAddress"),
                    readStr(body, "sourceVnicId"),
                    readStr(body, "destType"),
                    readStr(body, "destAddress"),
                    readStr(body, "destVnicId"),
                    readStr(body, "protocol"),
                    readInt(body, "sourcePort"),
                    readInt(body, "destPort"),
                    readInt(body, "icmpType"),
                    readInt(body, "icmpCode"),
                    readBool(body, "biDirectional")
            ));
        } catch (Exception e) {
            log.warn("执行网络路径分析失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "网络路径分析失败"));
        }
    }

    @GetMapping("/tests")
    public ApiResponse listTests(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(networkPathService.listSavedTests(tenantId));
        } catch (Exception e) {
            log.warn("查询已保存的网络路径测试失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询已保存测试失败"));
        }
    }

    @PostMapping("/test/save")
    public ApiResponse saveTest(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(networkPathService.saveTest(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "sourceType"),
                    readStr(body, "sourceAddress"),
                    readStr(body, "sourceVnicId"),
                    readStr(body, "destType"),
                    readStr(body, "destAddress"),
                    readStr(body, "destVnicId"),
                    readStr(body, "protocol"),
                    readInt(body, "sourcePort"),
                    readInt(body, "destPort"),
                    readInt(body, "icmpType"),
                    readInt(body, "icmpCode"),
                    readBool(body, "biDirectional")
            ));
        } catch (Exception e) {
            log.warn("保存网络路径测试失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "保存网络路径测试失败"));
        }
    }

    @PostMapping("/test/delete")
    public ApiResponse deleteTest(@RequestBody Map<String, Object> body) {
        try {
            networkPathService.deleteSavedTest(readLong(body, "tenantId"), readStr(body, "testId"));
            return ApiResponse.success("已删除路径测试");
        } catch (Exception e) {
            log.warn("删除网络路径测试失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除路径测试失败"));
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

    private static Boolean readBool(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        return Boolean.parseBoolean(String.valueOf(value).trim());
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
