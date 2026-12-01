package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciInstanceAgentService;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.Map;

/**
 * 实例云端监控与 Cloud Agent 插件配置接口
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/instances")
@AuditLog(title = "实例监控与代理")
public class OciInstanceAgentController extends BaseController {

    @Resource
    private OciInstanceAgentService instanceAgentService;

    @GetMapping("/{instanceId}/agent-config")
    public ResponseEntity<ApiResponse> getAgentConfig(@PathVariable("instanceId") String instanceId) {
        try {
            Map<String, Object> data = instanceAgentService.getAgentConfig(instanceId);
            return ResponseEntity.ok(ApiResponse.success("success", data));
        } catch (OciPermissionDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.warn("获取实例监控与代理配置失败 instanceId={}: {}", instanceId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("获取实例监控与代理配置失败：" + e.getMessage()));
        }
    }

    @PostMapping("/{instanceId}/monitoring")
    public ResponseEntity<ApiResponse> toggleMonitoring(
            @PathVariable("instanceId") String instanceId,
            @RequestBody Map<String, Object> body) {
        try {
            Object raw = body != null ? body.get("enabled") : null;
            if (raw == null) {
                return ResponseEntity.badRequest().body(ApiResponse.error("缺少 enabled 参数"));
            }
            boolean enabled = raw instanceof Boolean
                    ? (Boolean) raw
                    : Boolean.parseBoolean(String.valueOf(raw));
            Map<String, Object> data = instanceAgentService.updateMonitoring(instanceId, enabled);
            return ResponseEntity.ok(ApiResponse.success(
                    enabled ? "已开启实例监控（云端代理通常在 1–2 分钟内开始上报指标）" : "已关闭实例监控",
                    data));
        } catch (OciPermissionDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.warn("切换实例监控开关失败 instanceId={}: {}", instanceId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("更新实例监控开关失败：" + e.getMessage()));
        }
    }

    @PostMapping("/{instanceId}/agent-config")
    public ResponseEntity<ApiResponse> updateAgentConfig(
            @PathVariable("instanceId") String instanceId,
            @RequestBody Map<String, Object> body) {
        try {
            Map<String, Object> data = instanceAgentService.updateAgentConfig(instanceId, body);
            return ResponseEntity.ok(ApiResponse.success("实例代理与监控配置已更新", data));
        } catch (OciPermissionDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.warn("更新实例代理配置失败 instanceId={}: {}", instanceId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("更新实例代理配置失败：" + e.getMessage()));
        }
    }
}
