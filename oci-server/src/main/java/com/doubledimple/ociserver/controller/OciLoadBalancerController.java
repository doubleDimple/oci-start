package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciLoadBalancerService;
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
 * OCI Flexible Load Balancer (L7 弹性负载均衡器) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/load-balancer")
@AuditLog(title = "弹性负载均衡器")
public class OciLoadBalancerController extends BaseController {

    @Resource
    private OciLoadBalancerService loadBalancerService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(loadBalancerService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询 Flexible Load Balancer 失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询负载均衡器失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse create(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(loadBalancerService.createLoadBalancer(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStringList(body, "subnetIds"),
                    readBool(body, "isPrivate"),
                    readInt(body, "minBandwidthMbps"),
                    readInt(body, "maxBandwidthMbps"),
                    readInt(body, "listenerPort"),
                    readStr(body, "listenerProtocol"),
                    readStr(body, "backendIp"),
                    readInt(body, "backendPort"),
                    readStr(body, "healthCheckPath")
            ));
        } catch (Exception e) {
            log.warn("创建 Flexible Load Balancer 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建负载均衡器失败"));
        }
    }

    @PostMapping("/backend/add")
    public ApiResponse addBackend(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(loadBalancerService.addBackend(
                    readLong(body, "tenantId"),
                    readStr(body, "loadBalancerId"),
                    readStr(body, "backendSetName"),
                    readStr(body, "ipAddress"),
                    readInt(body, "port"),
                    readInt(body, "weight")
            ));
        } catch (Exception e) {
            log.warn("添加 LB 后端失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "添加后端服务器失败"));
        }
    }

    @PostMapping("/backend/remove")
    public ApiResponse removeBackend(@RequestBody Map<String, Object> body) {
        try {
            loadBalancerService.removeBackend(
                    readLong(body, "tenantId"),
                    readStr(body, "loadBalancerId"),
                    readStr(body, "backendSetName"),
                    readStr(body, "backendName")
            );
            return ApiResponse.success("已提交移除后端请求");
        } catch (Exception e) {
            log.warn("移除 LB 后端失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "移除后端服务器失败"));
        }
    }

    @PostMapping("/delete")
    public ApiResponse delete(@RequestBody Map<String, Object> body) {
        try {
            loadBalancerService.deleteLoadBalancer(readLong(body, "tenantId"), readStr(body, "loadBalancerId"));
            return ApiResponse.success("已提交删除负载均衡器请求");
        } catch (Exception e) {
            log.warn("删除 LB 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除负载均衡器失败"));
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

    private static List<String> readStringList(Map<String, Object> body, String key) {
        List<String> out = new ArrayList<>();
        if (body == null) return out;
        Object v = body.get(key);
        if (v instanceof Collection) {
            for (Object item : (Collection<?>) v) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } else if (v instanceof String) {
            String raw = ((String) v).trim();
            if (!raw.isEmpty()) {
                for (String part : raw.split("[,\\s\\n\\r]+")) {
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
