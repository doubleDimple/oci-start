package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciNetworkLoadBalancerService;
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
 * OCI 四层网络负载均衡器 (NLB) 管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/nlb")
@AuditLog(title = "网络负载均衡器")
public class OciNetworkLoadBalancerController extends BaseController {

    @Resource
    private OciNetworkLoadBalancerService nlbService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(nlbService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询网络负载均衡器总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询网络负载均衡器总览失败"));
        }
    }

    @GetMapping("/detail")
    public ApiResponse getDetail(@RequestParam Long tenantId, @RequestParam String nlbId) {
        try {
            return ApiResponse.success(nlbService.getDetail(tenantId, nlbId));
        } catch (Exception e) {
            log.warn("查询 NLB 详情失败 tenantId={}, nlbId={}: {}", tenantId, nlbId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询 NLB 详情失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse createNlb(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(nlbService.createNlb(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "subnetId"),
                    readBool(body, "isPrivate"),
                    readStr(body, "reservedIpId"),
                    readBool(body, "isPreserveSourceDestination")
            ));
        } catch (Exception e) {
            log.warn("创建 NLB 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建网络负载均衡器失败"));
        }
    }

    @PostMapping("/delete")
    public ApiResponse deleteNlb(@RequestBody Map<String, Object> body) {
        try {
            nlbService.deleteNlb(readLong(body, "tenantId"), readStr(body, "nlbId"));
            return ApiResponse.success("已提交删除负载均衡器请求");
        } catch (Exception e) {
            log.warn("删除 NLB 失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除网络负载均衡器失败"));
        }
    }

    @PostMapping("/backend-set/create")
    public ApiResponse createBackendSet(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(nlbService.createBackendSet(
                    readLong(body, "tenantId"),
                    readStr(body, "nlbId"),
                    readStr(body, "name"),
                    readStr(body, "policy"),
                    readBool(body, "isPreserveSource"),
                    readStr(body, "healthProtocol"),
                    readInt(body, "healthPort"),
                    readStr(body, "healthUrlPath"),
                    readInt(body, "intervalInMillis"),
                    readInt(body, "timeoutInMillis"),
                    readInt(body, "retries")
            ));
        } catch (Exception e) {
            log.warn("创建后端集失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建后端集失败"));
        }
    }

    @PostMapping("/backend-set/delete")
    public ApiResponse deleteBackendSet(@RequestBody Map<String, Object> body) {
        try {
            nlbService.deleteBackendSet(readLong(body, "tenantId"), readStr(body, "nlbId"), readStr(body, "backendSetName"));
            return ApiResponse.success("已提交删除后端集请求");
        } catch (Exception e) {
            log.warn("删除后端集失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除后端集失败"));
        }
    }

    @PostMapping("/listener/create")
    public ApiResponse createListener(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(nlbService.createListener(
                    readLong(body, "tenantId"),
                    readStr(body, "nlbId"),
                    readStr(body, "name"),
                    readStr(body, "defaultBackendSetName"),
                    readInt(body, "port"),
                    readStr(body, "protocol")
            ));
        } catch (Exception e) {
            log.warn("创建监听器失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建监听器失败"));
        }
    }

    @PostMapping("/listener/delete")
    public ApiResponse deleteListener(@RequestBody Map<String, Object> body) {
        try {
            nlbService.deleteListener(readLong(body, "tenantId"), readStr(body, "nlbId"), readStr(body, "listenerName"));
            return ApiResponse.success("已提交删除监听器请求");
        } catch (Exception e) {
            log.warn("删除监听器失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除监听器失败"));
        }
    }

    @PostMapping("/backend/create")
    public ApiResponse createBackend(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(nlbService.createBackend(
                    readLong(body, "tenantId"),
                    readStr(body, "nlbId"),
                    readStr(body, "backendSetName"),
                    readStr(body, "ipAddress"),
                    readStr(body, "targetId"),
                    readInt(body, "port"),
                    readInt(body, "weight")
            ));
        } catch (Exception e) {
            log.warn("添加后端节点失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "添加后端节点失败"));
        }
    }

    @PostMapping("/backend/delete")
    public ApiResponse deleteBackend(@RequestBody Map<String, Object> body) {
        try {
            nlbService.deleteBackend(
                    readLong(body, "tenantId"),
                    readStr(body, "nlbId"),
                    readStr(body, "backendSetName"),
                    readStr(body, "backendName")
            );
            return ApiResponse.success("已提交移除后端节点请求");
        } catch (Exception e) {
            log.warn("移除后端节点失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "移除后端节点失败"));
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

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        return e.getMessage();
    }
}
