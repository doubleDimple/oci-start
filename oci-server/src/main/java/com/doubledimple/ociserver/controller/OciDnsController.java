package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciDnsService;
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
 * OCI DNS 区域与解析记录控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/dns")
@AuditLog(title = "OCI DNS 域名解析")
public class OciDnsController extends BaseController {

    @Resource
    private OciDnsService dnsService;

    @GetMapping("/zones")
    public ApiResponse listZones(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(dnsService.listZones(tenantId));
        } catch (Exception e) {
            log.warn("查询 OCI DNS Zones 失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 DNS 区域失败"));
        }
    }

    @GetMapping("/records")
    public ApiResponse getRecords(
            @RequestParam Long tenantId,
            @RequestParam String zoneNameOrId,
            @RequestParam(required = false) String rtype,
            @RequestParam(required = false) String keyword) {
        try {
            return ApiResponse.success(dnsService.getZoneRecords(tenantId, zoneNameOrId, rtype, keyword));
        } catch (Exception e) {
            log.warn("查询 OCI DNS 记录失败 zone={}: {}", zoneNameOrId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 DNS 记录失败"));
        }
    }

    @PostMapping("/zone/create")
    public ApiResponse createZone(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(dnsService.createZone(readLong(body, "tenantId"), readStr(body, "zoneName")));
        } catch (Exception e) {
            log.warn("创建 OCI DNS Zone 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建 DNS 区域失败"));
        }
    }

    @PostMapping("/zone/delete")
    public ApiResponse deleteZone(@RequestBody Map<String, Object> body) {
        try {
            dnsService.deleteZone(readLong(body, "tenantId"), readStr(body, "zoneNameOrId"));
            return ApiResponse.success("已删除 DNS 区域");
        } catch (Exception e) {
            log.warn("删除 OCI DNS Zone 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除 DNS 区域失败"));
        }
    }

    @PostMapping("/record/add")
    public ApiResponse addRecord(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(dnsService.addRecord(
                    readLong(body, "tenantId"),
                    readStr(body, "zoneNameOrId"),
                    readStr(body, "zoneName"),
                    readStr(body, "domain"),
                    readStr(body, "rtype"),
                    readInt(body, "ttl"),
                    readStr(body, "rdata")
            ));
        } catch (Exception e) {
            log.warn("添加 OCI DNS 记录失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "添加 DNS 记录失败"));
        }
    }

    @PostMapping("/record/delete")
    public ApiResponse deleteRecord(@RequestBody Map<String, Object> body) {
        try {
            dnsService.deleteRecord(
                    readLong(body, "tenantId"),
                    readStr(body, "zoneNameOrId"),
                    readStr(body, "domain"),
                    readStr(body, "rtype"),
                    readStr(body, "rdata"),
                    readStr(body, "recordHash")
            );
            return ApiResponse.success("已删除 DNS 记录");
        } catch (Exception e) {
            log.warn("删除 OCI DNS 记录失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除 DNS 记录失败"));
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

    private static Integer readInt(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object v = body.get(key);
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).intValue();
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : Integer.parseInt(s);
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
