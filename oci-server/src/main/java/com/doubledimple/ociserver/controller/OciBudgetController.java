package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciBudgetService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.Map;

/**
 * OCI 预算与超额预警管理 (Budgets API) 控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/budgets")
@AuditLog(title = "预算管理")
public class OciBudgetController extends BaseController {

    @Resource
    private OciBudgetService budgetService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(budgetService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询预算总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询预算总览失败"));
        }
    }

    @PostMapping("/create")
    public ApiResponse createBudget(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(budgetService.createBudget(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readStr(body, "description"),
                    readDecimal(body, "amount"),
                    readInt(body, "budgetProcessingPeriodStartOffset"),
                    readStr(body, "targetCompartmentId"),
                    readStr(body, "alertType"),
                    readStr(body, "thresholdType"),
                    readDecimal(body, "alertThreshold"),
                    readStr(body, "alertRecipients"),
                    readStr(body, "alertMessage")
            ));
        } catch (Exception e) {
            log.warn("创建预算失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建预算失败"));
        }
    }

    @PostMapping("/update")
    public ApiResponse updateBudget(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(budgetService.updateBudget(
                    readLong(body, "tenantId"),
                    readStr(body, "budgetId"),
                    readStr(body, "displayName"),
                    readStr(body, "description"),
                    readDecimal(body, "amount"),
                    readInt(body, "budgetProcessingPeriodStartOffset")
            ));
        } catch (Exception e) {
            log.warn("更新预算失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新预算失败"));
        }
    }

    @PostMapping("/delete")
    public ApiResponse deleteBudget(@RequestBody Map<String, Object> body) {
        try {
            budgetService.deleteBudget(
                    readLong(body, "tenantId"),
                    readStr(body, "budgetId")
            );
            return ApiResponse.success("已删除预算");
        } catch (Exception e) {
            log.warn("删除预算失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除预算失败"));
        }
    }

    @PostMapping("/alert-rule/create")
    public ApiResponse createAlertRule(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(budgetService.createAlertRule(
                    readLong(body, "tenantId"),
                    readStr(body, "budgetId"),
                    readStr(body, "displayName"),
                    readStr(body, "alertType"),
                    readStr(body, "thresholdType"),
                    readDecimal(body, "threshold"),
                    readStr(body, "recipients"),
                    readStr(body, "message")
            ));
        } catch (Exception e) {
            log.warn("创建预算预警规则失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建预算预警规则失败"));
        }
    }

    @PostMapping("/alert-rule/delete")
    public ApiResponse deleteAlertRule(@RequestBody Map<String, Object> body) {
        try {
            budgetService.deleteAlertRule(
                    readLong(body, "tenantId"),
                    readStr(body, "budgetId"),
                    readStr(body, "alertRuleId")
            );
            return ApiResponse.success("已删除预警规则");
        } catch (Exception e) {
            log.warn("删除预算预警规则失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除预算预警规则失败"));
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

    private static BigDecimal readDecimal(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof BigDecimal) return (BigDecimal) value;
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : new BigDecimal(s);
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
