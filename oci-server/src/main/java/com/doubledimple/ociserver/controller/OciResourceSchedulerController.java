package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciResourceSchedulerService;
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
 * OCI Resource Scheduler 云端定时任务控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/scheduler")
@AuditLog(title = "云端定时调度")
public class OciResourceSchedulerController extends BaseController {

    @Resource
    private OciResourceSchedulerService schedulerService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(schedulerService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询 Resource Scheduler 计划失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询定时调度计划失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse createSchedule(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(schedulerService.createSchedule(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "description"),
                    readStr(body, "action"),
                    readStr(body, "recurrenceType"),
                    readStr(body, "recurrenceDetails"),
                    readStringList(body, "resourceIds"),
                    readStr(body, "localTimeZone")
            ));
        } catch (Exception e) {
            log.warn("创建定时调度计划失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建定时调度计划失败"));
        }
    }

    @PostMapping("/activate")
    public ApiResponse activate(@RequestBody Map<String, Object> body) {
        try {
            schedulerService.activateSchedule(readLong(body, "tenantId"), readStr(body, "scheduleId"));
            return ApiResponse.success("已启用定时调度计划");
        } catch (Exception e) {
            log.warn("启用定时调度计划失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "启用定时调度计划失败"));
        }
    }

    @PostMapping("/deactivate")
    public ApiResponse deactivate(@RequestBody Map<String, Object> body) {
        try {
            schedulerService.deactivateSchedule(readLong(body, "tenantId"), readStr(body, "scheduleId"));
            return ApiResponse.success("已暂停定时调度计划");
        } catch (Exception e) {
            log.warn("暂停定时调度计划失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "暂停定时调度计划失败"));
        }
    }

    @PostMapping("/delete")
    public ApiResponse delete(@RequestBody Map<String, Object> body) {
        try {
            schedulerService.deleteSchedule(readLong(body, "tenantId"), readStr(body, "scheduleId"));
            return ApiResponse.success("已删除定时调度计划");
        } catch (Exception e) {
            log.warn("删除定时调度计划失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除定时调度计划失败"));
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
                for (String part : raw.split("[,\\n\\r]+")) {
                    String s = part.trim();
                    if (!s.isEmpty()) out.add(s);
                }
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
