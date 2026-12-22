package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.budget.Budget;
import com.oracle.bmc.budget.BudgetClient;
import com.oracle.bmc.budget.model.AlertRule;
import com.oracle.bmc.budget.model.AlertRuleSummary;
import com.oracle.bmc.budget.model.AlertType;
import com.oracle.bmc.budget.model.BudgetSummary;
import com.oracle.bmc.budget.model.CreateAlertRuleDetails;
import com.oracle.bmc.budget.model.CreateBudgetDetails;
import com.oracle.bmc.budget.model.LifecycleState;
import com.oracle.bmc.budget.model.ResetPeriod;
import com.oracle.bmc.budget.model.TargetType;
import com.oracle.bmc.budget.model.ThresholdType;
import com.oracle.bmc.budget.model.UpdateBudgetDetails;
import com.oracle.bmc.budget.requests.CreateAlertRuleRequest;
import com.oracle.bmc.budget.requests.CreateBudgetRequest;
import com.oracle.bmc.budget.requests.DeleteAlertRuleRequest;
import com.oracle.bmc.budget.requests.DeleteBudgetRequest;
import com.oracle.bmc.budget.requests.ListAlertRulesRequest;
import com.oracle.bmc.budget.requests.ListBudgetsRequest;
import com.oracle.bmc.budget.requests.UpdateBudgetRequest;
import com.oracle.bmc.budget.responses.CreateAlertRuleResponse;
import com.oracle.bmc.budget.responses.CreateBudgetResponse;
import com.oracle.bmc.budget.responses.ListAlertRulesResponse;
import com.oracle.bmc.budget.responses.ListBudgetsResponse;
import com.oracle.bmc.budget.responses.UpdateBudgetResponse;
import com.oracle.bmc.identity.model.RegionSubscription;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI 预算与费用预警管理服务（Budgets API，运行于租户主区域）：
 * - 查询租户所有预算、实时支出/预测支出、使用率与告警规则
 * - 创建预算（支持一步同步创建首条费用预警规则）、更新预算、删除预算
 * - 新增/删除预算告警规则（支持 ACTUAL / FORECAST 与 PERCENTAGE / ABSOLUTE）
 */
@Slf4j
@Service
public class OciBudgetService {

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal WARNING_THRESHOLD_PCT = new BigDecimal("80");
    private static final int MAX_DISPLAY_NAME_LENGTH = 100;
    private static final Pattern OCI_DISPLAY_NAME = Pattern.compile("^[a-zA-Z0-9._-]+$");
    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Budget> budgetClientFactory;
    private final BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver;

    @Autowired
    public OciBudgetService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> BudgetClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                null
        );
    }

    OciBudgetService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Budget> budgetClientFactory,
            BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.budgetClientFactory = budgetClientFactory;
        this.homeRegionResolver = homeRegionResolver != null ? homeRegionResolver : this::defaultResolveHomeRegion;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String tenancyId = requireTenancyId(tenant);

        return withBudgetClient(tenant, (client, homeRegion) -> {
            List<BudgetSummary> rawBudgets = listAllBudgets(client, tenancyId);

            int activeBudgets = 0;
            int totalAlertRules = 0;
            int exceededCount = 0;
            int warningCount = 0;
            BigDecimal totalBudgetAmount = BigDecimal.ZERO;
            BigDecimal totalActualSpend = BigDecimal.ZERO;
            BigDecimal totalForecastedSpend = BigDecimal.ZERO;
            List<String> warnings = new ArrayList<>();

            List<Map<String, Object>> budgetRows = new ArrayList<>();
            for (BudgetSummary item : rawBudgets) {
                if (item.getLifecycleState() == LifecycleState.Inactive) {
                    continue;
                }
                activeBudgets++;

                List<Map<String, Object>> ruleRows = new ArrayList<>();
                try {
                    List<AlertRuleSummary> rules = listAllAlertRules(client, item.getId());
                    for (AlertRuleSummary rule : rules) {
                        if (rule.getLifecycleState() == LifecycleState.Inactive) {
                            continue;
                        }
                        ruleRows.add(toAlertRuleMap(rule));
                    }
                } catch (Exception e) {
                    log.debug("查询预算告警规则失败 budgetId={}: {}", item.getId(), e.getMessage());
                    warnings.add("部分预算告警规则读取失败: " + safeName(item.getDisplayName(), item.getId()));
                }
                totalAlertRules += ruleRows.size();

                BigDecimal amount = nonNullDecimal(item.getAmount());
                BigDecimal actual = nonNullDecimal(item.getActualSpend());
                BigDecimal forecast = nonNullDecimal(item.getForecastedSpend());
                totalBudgetAmount = totalBudgetAmount.add(amount);
                totalActualSpend = totalActualSpend.add(actual);
                totalForecastedSpend = totalForecastedSpend.add(forecast);

                BigDecimal usagePct = calcPercent(actual, amount);
                BigDecimal forecastPct = calcPercent(forecast, amount);

                boolean exceeded = amount.compareTo(BigDecimal.ZERO) > 0 && actual.compareTo(amount) >= 0;
                boolean warning = !exceeded && amount.compareTo(BigDecimal.ZERO) > 0
                        && (forecast.compareTo(amount) >= 0 || usagePct.compareTo(WARNING_THRESHOLD_PCT) >= 0);
                if (exceeded) {
                    exceededCount++;
                } else if (warning) {
                    warningCount++;
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.getId());
                row.put("displayName", safeName(item.getDisplayName(), item.getId()));
                row.put("description", item.getDescription());
                row.put("compartmentId", item.getCompartmentId());
                row.put("targetType", item.getTargetType() != null ? item.getTargetType().getValue() : "COMPARTMENT");
                row.put("targets", item.getTargets() != null ? item.getTargets() : Collections.emptyList());
                row.put("amount", amount.doubleValue());
                row.put("actualSpend", actual.doubleValue());
                row.put("forecastedSpend", forecast.doubleValue());
                row.put("usagePercent", usagePct.doubleValue());
                row.put("forecastPercent", forecastPct.doubleValue());
                row.put("status", exceeded ? "EXCEEDED" : (warning ? "WARNING" : "HEALTHY"));
                row.put("resetPeriod", item.getResetPeriod() != null ? item.getResetPeriod().getValue() : "MONTHLY");
                row.put("processingPeriodType", item.getProcessingPeriodType() != null ? item.getProcessingPeriodType().getValue() : null);
                row.put("budgetProcessingPeriodStartOffset", item.getBudgetProcessingPeriodStartOffset());
                row.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : null);
                row.put("alertRuleCount", ruleRows.size());
                row.put("alertRules", ruleRows);
                row.put("timeSpendComputed", formatDate(item.getTimeSpendComputed()));
                row.put("timeCreated", formatDate(item.getTimeCreated()));
                budgetRows.add(row);
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalBudgets", budgetRows.size());
            summary.put("activeBudgets", activeBudgets);
            summary.put("alertRuleCount", totalAlertRules);
            summary.put("exceededCount", exceededCount);
            summary.put("warningCount", warningCount);
            summary.put("totalBudgetAmount", round2(totalBudgetAmount).doubleValue());
            summary.put("totalActualSpend", round2(totalActualSpend).doubleValue());
            summary.put("totalForecastedSpend", round2(totalForecastedSpend).doubleValue());
            summary.put("protected", activeBudgets > 0 && totalAlertRules > 0);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("homeRegion", homeRegion);
            result.put("summary", summary);
            result.put("budgets", budgetRows);
            result.put("warnings", warnings);
            return result;
        });
    }

    public Map<String, Object> createBudget(
            Long tenantId,
            String displayName,
            String description,
            BigDecimal amount,
            Integer startOffset,
            String targetCompartmentId,
            String alertType,
            String thresholdType,
            BigDecimal alertThreshold,
            String alertRecipients,
            String alertMessage) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String tenancyId = requireTenancyId(tenant);

        String safeDisplayName = validateDisplayName(displayName, "预算名称");
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("预算金额必须大于 0");
        }
        if (startOffset != null && (startOffset < 1 || startOffset > 28)) {
            throw new IllegalArgumentException("账单周期起始日偏移必须在 1 到 28 之间");
        }
        String target = StringUtils.defaultIfBlank(StringUtils.trimToNull(targetCompartmentId), tenancyId);

        boolean shouldCreateAlert = StringUtils.isNotBlank(alertRecipients) || alertThreshold != null;
        AlertType parsedAlertType = null;
        ThresholdType parsedThresholdType = null;
        String normalizedRecipients = null;
        if (shouldCreateAlert) {
            if (alertThreshold == null || alertThreshold.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("预警阈值必须大于 0");
            }
            normalizedRecipients = normalizeRecipients(alertRecipients);
            parsedAlertType = parseAlertType(alertType);
            parsedThresholdType = parseThresholdType(thresholdType);
        }

        final AlertType finalAlertType = parsedAlertType;
        final ThresholdType finalThresholdType = parsedThresholdType;
        final String finalRecipients = normalizedRecipients;

        return withBudgetClient(tenant, (client, homeRegion) -> {
            CreateBudgetDetails.Builder detailsBuilder = CreateBudgetDetails.builder()
                    .compartmentId(tenancyId)
                    .displayName(safeDisplayName)
                    .description(StringUtils.trimToNull(description))
                    .amount(amount)
                    .resetPeriod(ResetPeriod.Monthly)
                    .targetType(TargetType.Compartment)
                    .targets(Collections.singletonList(target));
            if (startOffset != null) {
                detailsBuilder.budgetProcessingPeriodStartOffset(startOffset);
            }

            CreateBudgetResponse resp = client.createBudget(CreateBudgetRequest.builder()
                    .createBudgetDetails(detailsBuilder.build())
                    .build());
            com.oracle.bmc.budget.model.Budget created = resp.getBudget();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created.getId());
            out.put("displayName", created.getDisplayName());
            out.put("amount", created.getAmount() != null ? created.getAmount().doubleValue() : amount.doubleValue());
            out.put("homeRegion", homeRegion);

            if (shouldCreateAlert && created.getId() != null) {
                try {
                    CreateAlertRuleResponse ruleResp = client.createAlertRule(CreateAlertRuleRequest.builder()
                            .budgetId(created.getId())
                            .createAlertRuleDetails(CreateAlertRuleDetails.builder()
                                    .displayName(buildInitialAlertRuleDisplayName(safeDisplayName))
                                    .type(finalAlertType)
                                    .thresholdType(finalThresholdType)
                                    .threshold(alertThreshold)
                                    .recipients(finalRecipients)
                                    .message(StringUtils.trimToNull(alertMessage))
                                    .build())
                            .build());
                    if (ruleResp != null && ruleResp.getAlertRule() != null) {
                        out.put("alertRuleId", ruleResp.getAlertRule().getId());
                    }
                } catch (Exception e) {
                    log.warn("预算已创建但初始预警规则创建失败 budgetId={}: {}", created.getId(), e.getMessage());
                    out.put("alertRuleWarning", "预算已创建，但初始预警规则创建失败: " + e.getMessage());
                }
            }
            return out;
        });
    }

    public Map<String, Object> updateBudget(
            Long tenantId,
            String budgetId,
            String displayName,
            String description,
            BigDecimal amount,
            Integer startOffset) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String safeBudgetId = requireText(budgetId, "budgetId 不能为空");
        String safeDisplayName = StringUtils.isNotBlank(displayName)
                ? validateDisplayName(displayName, "预算名称")
                : null;
        if (amount != null && amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("预算金额必须大于 0");
        }
        if (startOffset != null && (startOffset < 1 || startOffset > 28)) {
            throw new IllegalArgumentException("账单周期起始日偏移必须在 1 到 28 之间");
        }

        return withBudgetClient(tenant, (client, homeRegion) -> {
            UpdateBudgetDetails.Builder builder = UpdateBudgetDetails.builder();
            if (safeDisplayName != null) {
                builder.displayName(safeDisplayName);
            }
            if (description != null) {
                builder.description(description.trim());
            }
            if (amount != null) {
                builder.amount(amount);
            }
            if (startOffset != null) {
                builder.budgetProcessingPeriodStartOffset(startOffset);
            }
            UpdateBudgetResponse resp = client.updateBudget(UpdateBudgetRequest.builder()
                    .budgetId(safeBudgetId)
                    .updateBudgetDetails(builder.build())
                    .build());
            com.oracle.bmc.budget.model.Budget updated = resp.getBudget();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", updated.getId());
            out.put("displayName", updated.getDisplayName());
            out.put("amount", updated.getAmount() != null ? updated.getAmount().doubleValue() : null);
            return out;
        });
    }

    public void deleteBudget(Long tenantId, String budgetId) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String safeBudgetId = requireText(budgetId, "budgetId 不能为空");
        withBudgetClient(tenant, (client, homeRegion) -> {
            client.deleteBudget(DeleteBudgetRequest.builder()
                    .budgetId(safeBudgetId)
                    .build());
            return null;
        });
    }

    public Map<String, Object> createAlertRule(
            Long tenantId,
            String budgetId,
            String displayName,
            String alertType,
            String thresholdType,
            BigDecimal threshold,
            String recipients,
            String message) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String safeBudgetId = requireText(budgetId, "budgetId 不能为空");
        if (threshold == null || threshold.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("预警阈值必须大于 0");
        }
        String normalizedRecipients = normalizeRecipients(recipients);
        AlertType parsedType = parseAlertType(alertType);
        ThresholdType parsedThresholdType = parseThresholdType(thresholdType);
        String trimmedName = StringUtils.trimToNull(displayName);
        String safeName = trimmedName != null
                ? validateDisplayName(trimmedName, "预警规则名称")
                : buildDefaultAlertRuleDisplayName(parsedType, threshold, parsedThresholdType);

        return withBudgetClient(tenant, (client, homeRegion) -> {
            CreateAlertRuleResponse resp = client.createAlertRule(CreateAlertRuleRequest.builder()
                    .budgetId(safeBudgetId)
                    .createAlertRuleDetails(CreateAlertRuleDetails.builder()
                            .displayName(safeName)
                            .type(parsedType)
                            .thresholdType(parsedThresholdType)
                            .threshold(threshold)
                            .recipients(normalizedRecipients)
                            .message(StringUtils.trimToNull(message))
                            .build())
                    .build());
            AlertRule rule = resp.getAlertRule();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", rule.getId());
            out.put("budgetId", rule.getBudgetId());
            out.put("displayName", rule.getDisplayName());
            out.put("type", rule.getType() != null ? rule.getType().getValue() : parsedType.getValue());
            out.put("threshold", rule.getThreshold() != null ? rule.getThreshold().doubleValue() : threshold.doubleValue());
            out.put("thresholdType", rule.getThresholdType() != null ? rule.getThresholdType().getValue() : parsedThresholdType.getValue());
            out.put("recipients", rule.getRecipients());
            return out;
        });
    }

    public void deleteAlertRule(Long tenantId, String budgetId, String alertRuleId) {
        Tenant tenant = requireTenant(tenantId, "COST_READ");
        String safeBudgetId = requireText(budgetId, "budgetId 不能为空");
        String safeRuleId = requireText(alertRuleId, "alertRuleId 不能为空");
        withBudgetClient(tenant, (client, homeRegion) -> {
            client.deleteAlertRule(DeleteAlertRuleRequest.builder()
                    .budgetId(safeBudgetId)
                    .alertRuleId(safeRuleId)
                    .build());
            return null;
        });
    }

    private List<BudgetSummary> listAllBudgets(Budget client, String tenancyId) {
        List<BudgetSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListBudgetsResponse resp = client.listBudgets(ListBudgetsRequest.builder()
                    .compartmentId(tenancyId)
                    .targetType(ListBudgetsRequest.TargetType.All)
                    .limit(100)
                    .page(page)
                    .build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 10);
        return all;
    }

    private List<AlertRuleSummary> listAllAlertRules(Budget client, String budgetId) {
        List<AlertRuleSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListAlertRulesResponse resp = client.listAlertRules(ListAlertRulesRequest.builder()
                    .budgetId(budgetId)
                    .limit(100)
                    .page(page)
                    .build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    private static Map<String, Object> toAlertRuleMap(AlertRuleSummary rule) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rule.getId());
        m.put("budgetId", rule.getBudgetId());
        m.put("displayName", safeName(rule.getDisplayName(), rule.getId()));
        m.put("type", rule.getType() != null ? rule.getType().getValue() : "ACTUAL");
        m.put("threshold", rule.getThreshold() != null ? rule.getThreshold().doubleValue() : 0.0);
        m.put("thresholdType", rule.getThresholdType() != null ? rule.getThresholdType().getValue() : "PERCENTAGE");
        m.put("recipients", rule.getRecipients());
        m.put("message", rule.getMessage());
        m.put("lifecycleState", rule.getLifecycleState() != null ? rule.getLifecycleState().getValue() : null);
        m.put("timeCreated", formatDate(rule.getTimeCreated()));
        return m;
    }

    private <R> R withBudgetClient(Tenant tenant, BiFunction<Budget, String, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Budget client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String homeRegion = homeRegionResolver.apply(tenant, provider);
            client = budgetClientFactory.apply(provider);
            if (StringUtils.isNotBlank(homeRegion)) {
                client.setRegion(homeRegion);
            }
            return action.apply(client, homeRegion);
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    private String defaultResolveHomeRegion(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        try {
            List<RegionSubscription> regions = OciUtils.queryRegions(provider);
            if (regions != null) {
                for (RegionSubscription rs : regions) {
                    if (Boolean.TRUE.equals(rs.getIsHomeRegion()) && StringUtils.isNotBlank(rs.getRegionName())) {
                        return rs.getRegionName();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查询预算主区域回退本地字段 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        if (StringUtils.isNotBlank(tenant.getRegionEn())) {
            return tenant.getRegionEn().trim();
        }
        String code = RegionEnum.getCodeByName(tenant.getRegion());
        if (StringUtils.isNotBlank(code)) {
            return code;
        }
        if (StringUtils.isNotBlank(tenant.getRegion())) {
            return tenant.getRegion().trim();
        }
        return "us-ashburn-1";
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) {
            throw new IllegalArgumentException("tenantId 不能为空");
        }
        Tenant tenant = tenantRepository.findById(tenantId).orElse(null);
        if (tenant == null) {
            throw new IllegalArgumentException("租户不存在: " + tenantId);
        }
        if (StringUtils.isNotBlank(permission)) {
            OciPermissions.require(tenant, permission);
        }
        return tenant;
    }

    private static String requireTenancyId(Tenant tenant) {
        String id = StringUtils.trimToNull(tenant.getTenancy());
        if (id == null) {
            throw new IllegalArgumentException("租户缺少 Tenancy OCID");
        }
        return id;
    }

    private static String requireText(String value, String message) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    private static String validateDisplayName(String value, String fieldLabel) {
        String trimmed = requireText(value, fieldLabel + "不能为空");
        if (trimmed.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new IllegalArgumentException(fieldLabel + "长度不能超过 " + MAX_DISPLAY_NAME_LENGTH + " 个字符");
        }
        if (!OCI_DISPLAY_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(fieldLabel + "仅支持英文字母、数字及 . - _ 字符，不能包含空格、% 或中文");
        }
        return trimmed;
    }

    private static String buildInitialAlertRuleDisplayName(String budgetDisplayName) {
        String suffix = "-Alert";
        int maxPrefix = MAX_DISPLAY_NAME_LENGTH - suffix.length();
        String prefix = budgetDisplayName.length() > maxPrefix
                ? budgetDisplayName.substring(0, maxPrefix)
                : budgetDisplayName;
        return prefix + suffix;
    }

    private static String buildDefaultAlertRuleDisplayName(
            AlertType type, BigDecimal threshold, ThresholdType thresholdType) {
        String amountPart = threshold.stripTrailingZeros().toPlainString();
        String candidate = type.getValue() + "-" + amountPart
                + (thresholdType == ThresholdType.Percentage ? "PCT" : "");
        if (candidate.length() > MAX_DISPLAY_NAME_LENGTH) {
            return candidate.substring(0, MAX_DISPLAY_NAME_LENGTH);
        }
        return candidate;
    }

    private static String normalizeRecipients(String raw) {
        String trimmed = requireText(raw, "预警收件邮箱不能为空");
        String[] parts = trimmed.split("[,;\\s]+");
        List<String> valid = new ArrayList<>();
        for (String part : parts) {
            String email = part.trim();
            if (email.isEmpty()) {
                continue;
            }
            if (!SIMPLE_EMAIL.matcher(email).matches()) {
                throw new IllegalArgumentException("无效的邮箱地址: " + email);
            }
            valid.add(email);
        }
        if (valid.isEmpty()) {
            throw new IllegalArgumentException("预警收件邮箱不能为空");
        }
        return String.join(",", valid);
    }

    private static AlertType parseAlertType(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty() || "ACTUAL".equalsIgnoreCase(val)) {
            return AlertType.Actual;
        }
        if ("FORECAST".equalsIgnoreCase(val)) {
            return AlertType.Forecast;
        }
        throw new IllegalArgumentException("不支持的预警类型: " + raw);
    }

    private static ThresholdType parseThresholdType(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty() || "PERCENTAGE".equalsIgnoreCase(val)) {
            return ThresholdType.Percentage;
        }
        if ("ABSOLUTE".equalsIgnoreCase(val)) {
            return ThresholdType.Absolute;
        }
        throw new IllegalArgumentException("不支持的阈值类型: " + raw);
    }

    private static BigDecimal nonNullDecimal(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    private static BigDecimal round2(BigDecimal value) {
        return nonNullDecimal(value).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal calcPercent(BigDecimal spend, BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0 || spend == null) {
            return BigDecimal.ZERO;
        }
        return spend.multiply(HUNDRED).divide(amount, 1, RoundingMode.HALF_UP);
    }

    private static String safeName(String name, String fallback) {
        return StringUtils.isNotBlank(name) ? name : fallback;
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI Budget 客户端异常: {}", e.getMessage());
        }
    }

    private static String formatDate(Date date) {
        if (date == null) {
            return null;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }
}
