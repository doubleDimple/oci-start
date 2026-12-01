package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciMonitoringService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * OCI 原生云监控与告警 (Monitoring & Alarms) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/monitoring")
@AuditLog(title = "云监控与告警")
public class OciMonitoringController extends BaseController {

    @Resource
    private OciMonitoringService monitoringService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(monitoringService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询云监控与告警总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询云监控与告警总览失败"));
        }
    }

    @PostMapping("/metrics/query")
    public ApiResponse queryMetrics(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(monitoringService.queryMetrics(
                    readLong(body, "tenantId"),
                    readStr(body, "namespace"),
                    readStr(body, "metricName"),
                    readStr(body, "statistic"),
                    readStr(body, "interval"),
                    readStr(body, "resourceId"),
                    readInt(body, "hours"),
                    readStr(body, "customQuery"),
                    readStr(body, "compartmentId")
            ));
        } catch (Exception e) {
            log.warn("查询云监控指标失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询云监控指标失败"));
        }
    }

    @PostMapping("/alarm/create")
    public ApiResponse createAlarm(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(monitoringService.createAlarm(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "namespace"),
                    readStr(body, "query"),
                    readStr(body, "severity"),
                    readStr(body, "pendingDuration"),
                    readStr(body, "body"),
                    readStringList(body, "destinations"),
                    readBool(body, "isEnabled")
            ));
        } catch (Exception e) {
            log.warn("创建告警失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建告警规则失败"));
        }
    }

    @PostMapping("/alarm/toggle")
    public ApiResponse toggleAlarm(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(monitoringService.toggleAlarm(
                    readLong(body, "tenantId"),
                    readStr(body, "alarmId"),
                    readBool(body, "isEnabled")
            ));
        } catch (Exception e) {
            log.warn("切换告警开关失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新告警状态失败"));
        }
    }

    @PostMapping("/alarm/suppress")
    public ApiResponse suppressAlarm(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(monitoringService.suppressAlarm(
                    readLong(body, "tenantId"),
                    readStr(body, "alarmId"),
                    readInt(body, "durationMinutes"),
                    readStr(body, "description")
            ));
        } catch (Exception e) {
            log.warn("静默告警失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "设置告警静默失败"));
        }
    }

    @PostMapping("/alarm/unsuppress")
    public ApiResponse removeSuppression(@RequestBody Map<String, Object> body) {
        try {
            monitoringService.removeSuppression(readLong(body, "tenantId"), readStr(body, "alarmId"));
            return ApiResponse.success("已解除告警静默");
        } catch (Exception e) {
            log.warn("解除告警静默失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "解除告警静默失败"));
        }
    }

    @GetMapping("/alarm/history")
    public ApiResponse getAlarmHistory(@RequestParam Long tenantId, @RequestParam String alarmId) {
        try {
            return ApiResponse.success(monitoringService.getAlarmHistory(tenantId, alarmId));
        } catch (Exception e) {
            log.warn("查询告警历史失败 alarmId={}: {}", alarmId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询告警历史失败"));
        }
    }

    @PostMapping("/alarm/delete")
    public ApiResponse deleteAlarm(@RequestBody Map<String, Object> body) {
        try {
            monitoringService.deleteAlarm(readLong(body, "tenantId"), readStr(body, "alarmId"));
            return ApiResponse.success("已删除告警规则");
        } catch (Exception e) {
            log.warn("删除告警失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除告警规则失败"));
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

    private static Boolean readBool(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static List<String> readStringList(Map<String, Object> body, String key) {
        List<String> list = new ArrayList<>();
        if (body == null) return list;
        Object value = body.get(key);
        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                if (item != null) {
                    list.add(String.valueOf(item));
                }
            }
        } else if (value instanceof String) {
            for (String part : ((String) value).split("[,\\n]")) {
                if (!part.trim().isEmpty()) {
                    list.add(part.trim());
                }
            }
        }
        return list;
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
