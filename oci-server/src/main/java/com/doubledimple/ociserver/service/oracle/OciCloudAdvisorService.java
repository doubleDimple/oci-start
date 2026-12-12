package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.optimizer.Optimizer;
import com.oracle.bmc.optimizer.OptimizerClient;
import com.oracle.bmc.optimizer.model.Action;
import com.oracle.bmc.optimizer.model.CategorySummary;
import com.oracle.bmc.optimizer.model.Importance;
import com.oracle.bmc.optimizer.model.Recommendation;
import com.oracle.bmc.optimizer.model.RecommendationCount;
import com.oracle.bmc.optimizer.model.RecommendationSummary;
import com.oracle.bmc.optimizer.model.ResourceAction;
import com.oracle.bmc.optimizer.model.ResourceActionSummary;
import com.oracle.bmc.optimizer.model.ResourceCount;
import com.oracle.bmc.optimizer.model.Status;
import com.oracle.bmc.optimizer.model.UpdateRecommendationDetails;
import com.oracle.bmc.optimizer.model.UpdateResourceActionDetails;
import com.oracle.bmc.optimizer.requests.ListCategoriesRequest;
import com.oracle.bmc.optimizer.requests.ListRecommendationsRequest;
import com.oracle.bmc.optimizer.requests.ListResourceActionsRequest;
import com.oracle.bmc.optimizer.requests.UpdateRecommendationRequest;
import com.oracle.bmc.optimizer.requests.UpdateResourceActionRequest;
import com.oracle.bmc.optimizer.responses.ListCategoriesResponse;
import com.oracle.bmc.optimizer.responses.ListRecommendationsResponse;
import com.oracle.bmc.optimizer.responses.ListResourceActionsResponse;
import com.oracle.bmc.optimizer.responses.UpdateRecommendationResponse;
import com.oracle.bmc.optimizer.responses.UpdateResourceActionResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * OCI Cloud Advisor (Optimizer API) 官方云优化顾问服务（免费内置，运行于租户主区域）：
 * - 拉取 Cost Management / Performance / High Availability / Security 四大分类与预估节省
 * - 汇总待处理优化建议与涉及的资源动作清单
 * - 支持对建议或单条资源动作进行忽略 (DISMISSED)、延后 (POSTPONED) 或恢复 (PENDING)
 */
@Slf4j
@Service
public class OciCloudAdvisorService {

    private static final long MILLIS_PER_DAY = 24L * 60L * 60L * 1000L;

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Optimizer> optimizerClientFactory;
    private final BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver;

    @Autowired
    public OciCloudAdvisorService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> OptimizerClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                null
        );
    }

    OciCloudAdvisorService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Optimizer> optimizerClientFactory,
            BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.optimizerClientFactory = optimizerClientFactory;
        this.homeRegionResolver = homeRegionResolver != null ? homeRegionResolver : this::defaultResolveHomeRegion;
    }

    public Map<String, Object> getOverview(Long tenantId, String statusFilter) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        final Status parsedStatus = parseOptionalStatus(statusFilter);

        return withOptimizer(tenant, (client, homeRegion) -> {
            List<CategorySummary> rawCategories = listAllCategories(client, tenancyId);
            List<Map<String, Object>> categoryRows = new ArrayList<>();
            List<Map<String, Object>> recRows = new ArrayList<>();
            List<String> warnings = new ArrayList<>();

            BigDecimal totalSaving = BigDecimal.ZERO;
            int totalPendingRecs = 0;
            int totalPendingResources = 0;
            int criticalCount = 0;
            int highCount = 0;

            for (CategorySummary cat : rawCategories) {
                int catPendingResources = countResourceByStatus(cat.getResourceCounts(), Status.Pending);
                int catPendingRecs = countRecommendationsByImportance(cat.getRecommendationCounts());
                double catSaving = cat.getEstimatedCostSaving() != null ? cat.getEstimatedCostSaving() : 0.0;

                Map<String, Object> catRow = new LinkedHashMap<>();
                catRow.put("id", cat.getId());
                catRow.put("name", cat.getName());
                catRow.put("description", cat.getDescription());
                catRow.put("estimatedCostSaving", round2(catSaving));
                catRow.put("pendingRecommendations", catPendingRecs);
                catRow.put("pendingResources", catPendingResources);
                categoryRows.add(catRow);

                try {
                    List<RecommendationSummary> recs = listAllRecommendations(client, tenancyId, cat.getId(), parsedStatus);
                    for (RecommendationSummary rec : recs) {
                        int pendingRes = countResourceByStatus(rec.getResourceCounts(), Status.Pending);
                        int dismissedRes = countResourceByStatus(rec.getResourceCounts(), Status.Dismissed);
                        int postponedRes = countResourceByStatus(rec.getResourceCounts(), Status.Postponed);
                        int implementedRes = countResourceByStatus(rec.getResourceCounts(), Status.Implemented);

                        double recSaving = rec.getEstimatedCostSaving() != null ? rec.getEstimatedCostSaving() : 0.0;
                        if (rec.getStatus() == Status.Pending && pendingRes > 0) {
                            totalPendingRecs++;
                            totalPendingResources += pendingRes;
                            totalSaving = totalSaving.add(BigDecimal.valueOf(recSaving));
                            if (rec.getImportance() == Importance.Critical) {
                                criticalCount++;
                            } else if (rec.getImportance() == Importance.High) {
                                highCount++;
                            }
                        }

                        Map<String, Object> recRow = new LinkedHashMap<>();
                        recRow.put("id", rec.getId());
                        recRow.put("categoryId", cat.getId());
                        recRow.put("categoryName", cat.getName());
                        recRow.put("name", rec.getName());
                        recRow.put("description", rec.getDescription());
                        recRow.put("importance", rec.getImportance() != null ? rec.getImportance().getValue() : "LOW");
                        recRow.put("status", rec.getStatus() != null ? rec.getStatus().getValue() : "PENDING");
                        recRow.put("estimatedCostSaving", round2(recSaving));
                        recRow.put("pendingResourceCount", pendingRes);
                        recRow.put("dismissedResourceCount", dismissedRes);
                        recRow.put("postponedResourceCount", postponedRes);
                        recRow.put("implementedResourceCount", implementedRes);
                        recRow.put("timeStatusEnd", formatDate(rec.getTimeStatusEnd()));
                        recRow.put("timeUpdated", formatDate(rec.getTimeUpdated()));
                        recRows.add(recRow);
                    }
                } catch (Exception e) {
                    log.warn("拉取 Cloud Advisor 分类建议失败 category={}: {}", cat.getName(), e.getMessage());
                    warnings.add("分类「" + cat.getName() + "」建议加载失败: " + safeMessage(e));
                }
            }

            // 优先展示有待处理资源、预计节省高、重要度高的建议
            Collections.sort(recRows, new Comparator<Map<String, Object>>() {
                @Override
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    int pa = (Integer) a.get("pendingResourceCount");
                    int pb = (Integer) b.get("pendingResourceCount");
                    if ((pa > 0) != (pb > 0)) {
                        return pb > 0 ? 1 : -1;
                    }
                    double sa = (Double) a.get("estimatedCostSaving");
                    double sb = (Double) b.get("estimatedCostSaving");
                    int savingCmp = Double.compare(sb, sa);
                    if (savingCmp != 0) return savingCmp;
                    int impCmp = Integer.compare(
                            importanceRank(String.valueOf(a.get("importance"))),
                            importanceRank(String.valueOf(b.get("importance"))));
                    if (impCmp != 0) return impCmp;
                    return Integer.compare(pb, pa);
                }
            });

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalCategories", categoryRows.size());
            summary.put("totalRecommendations", recRows.size());
            summary.put("pendingRecommendations", totalPendingRecs);
            summary.put("totalPendingResources", totalPendingResources);
            summary.put("estimatedMonthlySaving", totalSaving.setScale(2, RoundingMode.HALF_UP).doubleValue());
            summary.put("criticalCount", criticalCount);
            summary.put("highCount", highCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("homeRegion", homeRegion);
            result.put("summary", summary);
            result.put("categories", categoryRows);
            result.put("recommendations", recRows);
            result.put("warnings", warnings);
            return result;
        });
    }

    public Map<String, Object> listResourceActions(Long tenantId, String recommendationId, String statusFilter) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeRecId = requireText(recommendationId, "recommendationId 不能为空");
        final Status parsedStatus = parseOptionalStatus(statusFilter);

        return withOptimizer(tenant, (client, homeRegion) -> {
            List<ResourceActionSummary> raw = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListResourceActionsRequest.Builder req = ListResourceActionsRequest.builder()
                        .compartmentId(tenancyId)
                        .compartmentIdInSubtree(true)
                        .recommendationId(safeRecId)
                        .includeResourceMetadata(true)
                        .limit(100)
                        .page(page);
                if (parsedStatus != null) {
                    req.status(parsedStatus);
                }
                ListResourceActionsResponse resp = client.listResourceActions(req.build());
                if (resp != null && resp.getResourceActionCollection() != null
                        && resp.getResourceActionCollection().getItems() != null) {
                    raw.addAll(resp.getResourceActionCollection().getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
            } while (StringUtils.isNotBlank(page) && ++guard < 5);

            List<Map<String, Object>> actions = new ArrayList<>(raw.size());
            for (ResourceActionSummary item : raw) {
                Action act = item.getAction();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.getId());
                row.put("recommendationId", item.getRecommendationId());
                row.put("resourceId", item.getResourceId());
                row.put("name", StringUtils.defaultIfBlank(item.getName(), item.getResourceId()));
                row.put("resourceType", item.getResourceType());
                row.put("compartmentId", item.getCompartmentId());
                row.put("compartmentName", item.getCompartmentName());
                row.put("estimatedCostSaving", round2(item.getEstimatedCostSaving() != null ? item.getEstimatedCostSaving() : 0.0));
                row.put("status", item.getStatus() != null ? item.getStatus().getValue() : "PENDING");
                row.put("actionType", act != null && act.getType() != null ? act.getType().getValue() : null);
                row.put("actionDescription", act != null ? act.getDescription() : null);
                row.put("actionUrl", act != null ? act.getUrl() : null);
                row.put("metadata", item.getMetadata() != null ? item.getMetadata() : Collections.emptyMap());
                row.put("timeStatusEnd", formatDate(item.getTimeStatusEnd()));
                row.put("timeUpdated", formatDate(item.getTimeUpdated()));
                actions.add(row);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("recommendationId", safeRecId);
            result.put("homeRegion", homeRegion);
            result.put("count", actions.size());
            result.put("actions", actions);
            return result;
        });
    }

    public Map<String, Object> updateRecommendationStatus(
            Long tenantId,
            String recommendationId,
            String status,
            Integer postponeDays) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeRecId = requireText(recommendationId, "recommendationId 不能为空");
        Status targetStatus = parseMutableStatus(status);
        Date endTime = resolvePostponeEndTime(targetStatus, postponeDays);

        return withOptimizer(tenant, (client, homeRegion) -> {
            UpdateRecommendationDetails.Builder details = UpdateRecommendationDetails.builder()
                    .status(targetStatus);
            if (endTime != null) {
                details.timeStatusEnd(endTime);
            }
            UpdateRecommendationResponse resp = client.updateRecommendation(UpdateRecommendationRequest.builder()
                    .recommendationId(safeRecId)
                    .updateRecommendationDetails(details.build())
                    .build());
            Recommendation rec = resp.getRecommendation();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", rec != null ? rec.getId() : safeRecId);
            out.put("status", rec != null && rec.getStatus() != null ? rec.getStatus().getValue() : targetStatus.getValue());
            out.put("timeStatusEnd", formatDate(rec != null ? rec.getTimeStatusEnd() : endTime));
            return out;
        });
    }

    public Map<String, Object> updateResourceActionStatus(
            Long tenantId,
            String resourceActionId,
            String status,
            Integer postponeDays) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeActionId = requireText(resourceActionId, "resourceActionId 不能为空");
        Status targetStatus = parseMutableStatus(status);
        Date endTime = resolvePostponeEndTime(targetStatus, postponeDays);

        return withOptimizer(tenant, (client, homeRegion) -> {
            UpdateResourceActionDetails.Builder details = UpdateResourceActionDetails.builder()
                    .status(targetStatus);
            if (endTime != null) {
                details.timeStatusEnd(endTime);
            }
            UpdateResourceActionResponse resp = client.updateResourceAction(UpdateResourceActionRequest.builder()
                    .resourceActionId(safeActionId)
                    .updateResourceActionDetails(details.build())
                    .build());
            ResourceAction act = resp.getResourceAction();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", act != null ? act.getId() : safeActionId);
            out.put("status", act != null && act.getStatus() != null ? act.getStatus().getValue() : targetStatus.getValue());
            out.put("timeStatusEnd", formatDate(act != null ? act.getTimeStatusEnd() : endTime));
            return out;
        });
    }

    private List<CategorySummary> listAllCategories(Optimizer client, String tenancyId) {
        List<CategorySummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListCategoriesResponse resp = client.listCategories(ListCategoriesRequest.builder()
                    .compartmentId(tenancyId)
                    .compartmentIdInSubtree(true)
                    .limit(100)
                    .page(page)
                    .build());
            if (resp != null && resp.getCategoryCollection() != null
                    && resp.getCategoryCollection().getItems() != null) {
                all.addAll(resp.getCategoryCollection().getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    private List<RecommendationSummary> listAllRecommendations(
            Optimizer client,
            String tenancyId,
            String categoryId,
            Status status) {
        List<RecommendationSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListRecommendationsRequest.Builder req = ListRecommendationsRequest.builder()
                    .compartmentId(tenancyId)
                    .compartmentIdInSubtree(true)
                    .categoryId(categoryId)
                    .limit(100)
                    .page(page);
            if (status != null) {
                req.status(status);
            }
            ListRecommendationsResponse resp = client.listRecommendations(req.build());
            if (resp != null && resp.getRecommendationCollection() != null
                    && resp.getRecommendationCollection().getItems() != null) {
                all.addAll(resp.getRecommendationCollection().getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    private <R> R withOptimizer(Tenant tenant, BiFunction<Optimizer, String, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Optimizer client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String homeRegion = homeRegionResolver.apply(tenant, provider);
            client = optimizerClientFactory.apply(provider);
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
            log.debug("查询 Cloud Advisor 主区域回退本地字段 tenantId={}: {}", tenant.getId(), e.getMessage());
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

    private static int countResourceByStatus(List<ResourceCount> counts, Status target) {
        if (counts == null) return 0;
        int total = 0;
        for (ResourceCount rc : counts) {
            if (rc != null && rc.getStatus() == target && rc.getCount() != null) {
                total += rc.getCount();
            }
        }
        return total;
    }

    private static int countRecommendationsByImportance(List<RecommendationCount> counts) {
        if (counts == null) return 0;
        int total = 0;
        for (RecommendationCount rc : counts) {
            if (rc != null && rc.getCount() != null) {
                total += rc.getCount();
            }
        }
        return total;
    }

    private static Status parseOptionalStatus(String raw) {
        String val = StringUtils.trimToNull(raw);
        if (val == null || "ALL".equalsIgnoreCase(val)) {
            return null;
        }
        for (Status s : Status.values()) {
            if (s != Status.UnknownEnumValue && (s.getValue().equalsIgnoreCase(val) || s.name().equalsIgnoreCase(val))) {
                return s;
            }
        }
        throw new IllegalArgumentException("不支持的状态筛选: " + raw);
    }

    private static Status parseMutableStatus(String raw) {
        String val = requireText(raw, "目标状态不能为空");
        if ("PENDING".equalsIgnoreCase(val)) return Status.Pending;
        if ("DISMISSED".equalsIgnoreCase(val)) return Status.Dismissed;
        if ("POSTPONED".equalsIgnoreCase(val)) return Status.Postponed;
        throw new IllegalArgumentException("仅支持将状态修改为 PENDING、DISMISSED 或 POSTPONED");
    }

    private static Date resolvePostponeEndTime(Status status, Integer postponeDays) {
        if (status != Status.Postponed) {
            return null;
        }
        int days = postponeDays != null ? postponeDays : 7;
        if (days < 1 || days > 365) {
            throw new IllegalArgumentException("延后天数必须在 1 到 365 之间");
        }
        return new Date(System.currentTimeMillis() + days * MILLIS_PER_DAY);
    }

    private static int importanceRank(String importance) {
        if ("CRITICAL".equalsIgnoreCase(importance)) return 1;
        if ("HIGH".equalsIgnoreCase(importance)) return 2;
        if ("MODERATE".equalsIgnoreCase(importance)) return 3;
        if ("LOW".equalsIgnoreCase(importance)) return 4;
        return 5;
    }

    private static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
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

    private static String safeMessage(Exception e) {
        return (e != null && StringUtils.isNotBlank(e.getMessage())) ? e.getMessage() : "未知错误";
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI Optimizer 客户端异常: {}", e.getMessage());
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
