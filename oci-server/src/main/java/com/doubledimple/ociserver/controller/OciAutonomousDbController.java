package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciAutonomousDbService;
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
 * OCI Autonomous Database (Always Free 自治数据库) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/adb")
@AuditLog(title = "自治数据库")
public class OciAutonomousDbController extends BaseController {

    @Resource
    private OciAutonomousDbService autonomousDbService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(autonomousDbService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询 Autonomous Database 列表失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询自治数据库列表失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse create(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(autonomousDbService.createDatabase(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "dbName"),
                    readStr(body, "dbWorkload"),
                    readStr(body, "adminPassword"),
                    readBool(body, "isFreeTier"),
                    readBool(body, "isMtlsConnectionRequired"),
                    readStr(body, "dbVersion")
            ));
        } catch (Exception e) {
            log.warn("创建 Autonomous Database 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建自治数据库失败"));
        }
    }

    @PostMapping("/start")
    public ApiResponse start(@RequestBody Map<String, Object> body) {
        try {
            autonomousDbService.startDatabase(readLong(body, "tenantId"), readStr(body, "autonomousDatabaseId"));
            return ApiResponse.success("已发送启动自治数据库请求");
        } catch (Exception e) {
            log.warn("启动 Autonomous Database 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "启动自治数据库失败"));
        }
    }

    @PostMapping("/stop")
    public ApiResponse stop(@RequestBody Map<String, Object> body) {
        try {
            autonomousDbService.stopDatabase(readLong(body, "tenantId"), readStr(body, "autonomousDatabaseId"));
            return ApiResponse.success("已发送停止自治数据库请求");
        } catch (Exception e) {
            log.warn("停止 Autonomous Database 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "停止自治数据库失败"));
        }
    }

    @PostMapping("/restart")
    public ApiResponse restart(@RequestBody Map<String, Object> body) {
        try {
            autonomousDbService.restartDatabase(readLong(body, "tenantId"), readStr(body, "autonomousDatabaseId"));
            return ApiResponse.success("已发送重启自治数据库请求");
        } catch (Exception e) {
            log.warn("重启 Autonomous Database 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "重启自治数据库失败"));
        }
    }

    @PostMapping("/delete")
    public ApiResponse delete(@RequestBody Map<String, Object> body) {
        try {
            autonomousDbService.deleteDatabase(readLong(body, "tenantId"), readStr(body, "autonomousDatabaseId"));
            return ApiResponse.success("已发送终止自治数据库请求");
        } catch (Exception e) {
            log.warn("删除 Autonomous Database 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "终止自治数据库失败"));
        }
    }

    private static Long readLong(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object v = body.get(key);
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).longValue();
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }

    private static Boolean readBool(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object v = body.get(key);
        if (v == null) return null;
        if (v instanceof Boolean) return (Boolean) v;
        return Boolean.parseBoolean(String.valueOf(v).trim());
    }

    private static String readStr(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
