package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.service.oracle.OciRunCommandService;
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
 * OCI Run Command 云端免 SSH 远程命令执行接口。
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/run-command")
public class OciRunCommandController extends BaseController {

    @Resource
    private OciRunCommandService ociRunCommandService;

    @GetMapping("/executions")
    public ApiResponse listExecutions(
            @RequestParam String instanceId,
            @RequestParam(required = false) Integer limit) {
        try {
            return ApiResponse.success(ociRunCommandService.listExecutions(instanceId, limit));
        } catch (Exception e) {
            log.warn("查询远程命令历史失败 instanceId={}: {}", instanceId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询远程命令历史失败"));
        }
    }

    @GetMapping("/execution")
    public ApiResponse getExecution(
            @RequestParam String instanceId,
            @RequestParam String commandId) {
        try {
            return ApiResponse.success(ociRunCommandService.getExecution(instanceId, commandId));
        } catch (Exception e) {
            log.warn("查询远程命令输出失败 instanceId={} commandId={}: {}", instanceId, commandId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询远程命令输出失败"));
        }
    }

    @PostMapping("/execute")
    public ApiResponse executeCommand(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociRunCommandService.createCommand(
                    readStr(body, "instanceId"),
                    readStr(body, "displayName"),
                    readStr(body, "scriptText"),
                    readInt(body, "timeoutSeconds")
            ));
        } catch (Exception e) {
            log.warn("下发远程命令失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "下发远程命令失败"));
        }
    }

    @PostMapping("/cancel")
    public ApiResponse cancelCommand(@RequestBody Map<String, Object> body) {
        try {
            ociRunCommandService.cancelCommand(readStr(body, "instanceId"), readStr(body, "commandId"));
            return ApiResponse.success("已提交取消命令请求");
        } catch (Exception e) {
            log.warn("取消远程命令失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "取消远程命令失败"));
        }
    }

    private static String readStr(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return "";
        return String.valueOf(body.get(key));
    }

    private static Integer readInt(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return null;
        String val = String.valueOf(body.get(key)).trim();
        if (val.isEmpty()) return null;
        try {
            return Integer.valueOf(val);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须为整数");
        }
    }

    private static String safeMessage(Exception e, String fallback) {
        return e.getMessage() != null && !e.getMessage().trim().isEmpty() ? e.getMessage() : fallback;
    }
}
