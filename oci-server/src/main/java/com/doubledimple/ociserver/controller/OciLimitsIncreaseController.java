package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciLimitsIncreaseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OCI 服务配额提额与申请扩区 (Limits Increase API) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/limits-increase")
@AuditLog(title = "配额提额与扩区")
public class OciLimitsIncreaseController extends BaseController {

    @Resource
    private OciLimitsIncreaseService limitsIncreaseService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(limitsIncreaseService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询配额提额总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询配额提额总览失败"));
        }
    }

    @GetMapping("/questions")
    public ApiResponse listQuestions(
            @RequestParam Long tenantId,
            @RequestParam String serviceName,
            @RequestParam(required = false) String limitName) {
        try {
            return ApiResponse.success(limitsIncreaseService.listQuestions(tenantId, serviceName, limitName));
        } catch (Exception e) {
            log.warn("查询提额问卷失败 tenantId={}, service={}: {}", tenantId, serviceName, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询提额问卷失败"));
        }
    }

    @GetMapping("/detail")
    public ApiResponse getDetail(@RequestParam Long tenantId, @RequestParam String requestId) {
        try {
            return ApiResponse.success(limitsIncreaseService.getRequestDetail(tenantId, requestId));
        } catch (Exception e) {
            log.warn("查询提额申请详情失败 tenantId={}, requestId={}: {}", tenantId, requestId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询提额申请详情失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse createRequest(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(limitsIncreaseService.createRequest(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "serviceName"),
                    readStr(body, "limitName"),
                    readStr(body, "region"),
                    readStr(body, "scope"),
                    readLong(body, "value"),
                    readStr(body, "justification"),
                    readAnswers(body, "questionnaireResponses")
            ));
        } catch (Exception e) {
            log.warn("提交配额提额/扩区申请失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "提交配额提额申请失败"));
        }
    }

    @PostMapping("/cancel")
    public ApiResponse cancelRequest(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(limitsIncreaseService.cancelRequest(
                    readLong(body, "tenantId"),
                    readStr(body, "requestId")
            ));
        } catch (Exception e) {
            log.warn("撤销配额提额申请失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "撤销配额提额申请失败"));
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

    private static List<Map<String, String>> readAnswers(Map<String, Object> body, String key) {
        List<Map<String, String>> list = new ArrayList<>();
        if (body == null) return list;
        Object value = body.get(key);
        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                if (item instanceof Map) {
                    Map<?, ?> raw = (Map<?, ?>) item;
                    Map<String, String> row = new LinkedHashMap<>();
                    if (raw.get("id") != null) row.put("id", String.valueOf(raw.get("id")));
                    if (raw.get("answer") != null) row.put("answer", String.valueOf(raw.get("answer")));
                    if (!row.isEmpty()) list.add(row);
                }
            }
        }
        return list;
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        String msg = e.getMessage();
        if (msg.contains("NotAuthorizedOrNotFound")) {
            return "无权调用配额提额接口（免费账号可能不支持扩区，或受限 API 缺少 limits-increase-requests 权限）";
        }
        if (msg.contains("FREE_TIER") || msg.contains("Free tier")) {
            return "当前为免费账号 (Free Tier)，官方策略暂不支持通过 API 提交扩区或配额提额";
        }
        return msg;
    }
}
