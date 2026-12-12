package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.cloudguard.CloudGuard;
import com.oracle.bmc.cloudguard.CloudGuardClient;
import com.oracle.bmc.cloudguard.model.CloudGuardStatus;
import com.oracle.bmc.cloudguard.model.Configuration;
import com.oracle.bmc.cloudguard.model.Problem;
import com.oracle.bmc.cloudguard.model.ProblemLifecycleDetail;
import com.oracle.bmc.cloudguard.model.ProblemLifecycleState;
import com.oracle.bmc.cloudguard.model.ProblemSummary;
import com.oracle.bmc.cloudguard.model.RiskLevel;
import com.oracle.bmc.cloudguard.model.SecurityScoreAggregation;
import com.oracle.bmc.cloudguard.model.UpdateProblemStatusDetails;
import com.oracle.bmc.cloudguard.requests.GetConfigurationRequest;
import com.oracle.bmc.cloudguard.requests.GetProblemRequest;
import com.oracle.bmc.cloudguard.requests.ListProblemsRequest;
import com.oracle.bmc.cloudguard.requests.RequestSecurityScoresRequest;
import com.oracle.bmc.cloudguard.requests.UpdateProblemStatusRequest;
import com.oracle.bmc.cloudguard.responses.GetConfigurationResponse;
import com.oracle.bmc.cloudguard.responses.GetProblemResponse;
import com.oracle.bmc.cloudguard.responses.ListProblemsResponse;
import com.oracle.bmc.cloudguard.responses.RequestSecurityScoresResponse;
import com.oracle.bmc.cloudguard.responses.UpdateProblemStatusResponse;
import com.oracle.bmc.identity.model.RegionSubscription;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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
 * OCI Cloud Guard 云安全态势巡检服务（免费内置）：
 * - 查询 Cloud Guard 启用状态、报告区域 (reportingRegion) 与租户安全评分
 * - 拉取全租户跨区间安全风险问题清单（Bucket 公开、高危安全组端口、异常 IAM 等）
 * - 查看风险详情与官方修复建议，并支持标记已解决 (RESOLVED)、忽略 (DISMISSED) 或重开 (OPEN)
 */
@Slf4j
@Service
public class OciCloudGuardService {

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, CloudGuard> cloudGuardClientFactory;
    private final BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver;

    @Autowired
    public OciCloudGuardService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> CloudGuardClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                null
        );
    }

    OciCloudGuardService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, CloudGuard> cloudGuardClientFactory,
            BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.cloudGuardClientFactory = cloudGuardClientFactory;
        this.homeRegionResolver = homeRegionResolver != null ? homeRegionResolver : this::defaultResolveHomeRegion;
    }

    public Map<String, Object> getOverview(Long tenantId, String riskLevelFilter, String statusDetailFilter) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        final RiskLevel parsedRisk = parseOptionalRiskLevel(riskLevelFilter);
        final ProblemLifecycleDetail parsedDetail = parseOptionalLifecycleDetail(statusDetailFilter);

        return withCloudGuard(tenant, (client, homeRegion) -> {
            List<String> warnings = new ArrayList<>();
            boolean enabled = false;
            String reportingRegion = homeRegion;

            try {
                GetConfigurationResponse cfgResp = client.getConfiguration(GetConfigurationRequest.builder()
                        .compartmentId(tenancyId)
                        .build());
                Configuration cfg = cfgResp != null ? cfgResp.getConfiguration() : null;
                if (cfg != null) {
                    enabled = cfg.getStatus() == CloudGuardStatus.Enabled;
                    if (StringUtils.isNotBlank(cfg.getReportingRegion())) {
                        reportingRegion = cfg.getReportingRegion().trim();
                    }
                }
            } catch (Exception e) {
                log.warn("读取 Cloud Guard 配置失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("读取 Cloud Guard 启用状态失败: " + safeMessage(e));
            }

            if (StringUtils.isNotBlank(reportingRegion)) {
                client.setRegion(reportingRegion);
            }

            Integer securityScore = null;
            String securityRating = null;
            List<Map<String, Object>> problemRows = new ArrayList<>();
            int criticalCount = 0;
            int highCount = 0;
            int mediumCount = 0;
            int lowCount = 0;
            int openCount = 0;

            if (enabled) {
                try {
                    RequestSecurityScoresResponse scoreResp = client.requestSecurityScores(
                            RequestSecurityScoresRequest.builder()
                                    .compartmentId(tenancyId)
                                    .build());
                    if (scoreResp != null && scoreResp.getSecurityScoreAggregationCollection() != null
                            && scoreResp.getSecurityScoreAggregationCollection().getItems() != null
                            && !scoreResp.getSecurityScoreAggregationCollection().getItems().isEmpty()) {
                        SecurityScoreAggregation agg = scoreResp.getSecurityScoreAggregationCollection().getItems().get(0);
                        securityScore = agg.getSecurityScore();
                        securityRating = agg.getSecurityRating() != null ? agg.getSecurityRating().getValue() : null;
                    }
                } catch (Exception e) {
                    log.debug("读取 Cloud Guard 安全评分失败 tenantId={}: {}", tenantId, e.getMessage());
                    warnings.add("安全评分暂不可用: " + safeMessage(e));
                }

                try {
                    List<ProblemSummary> rawProblems = listAllProblems(client, tenancyId, parsedRisk, parsedDetail);
                    for (ProblemSummary p : rawProblems) {
                        String riskVal = p.getRiskLevel() != null ? p.getRiskLevel().getValue() : "LOW";
                        String detailVal = p.getLifecycleDetail() != null ? p.getLifecycleDetail().getValue() : "OPEN";
                        if ("OPEN".equalsIgnoreCase(detailVal)) {
                            openCount++;
                        }
                        if ("CRITICAL".equalsIgnoreCase(riskVal)) criticalCount++;
                        else if ("HIGH".equalsIgnoreCase(riskVal)) highCount++;
                        else if ("MEDIUM".equalsIgnoreCase(riskVal)) mediumCount++;
                        else lowCount++;

                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", p.getId());
                        row.put("detectorRuleId", p.getDetectorRuleId());
                        row.put("detectorId", p.getDetectorId() != null ? p.getDetectorId().getValue() : null);
                        row.put("riskLevel", riskVal);
                        row.put("riskScore", p.getRiskScore());
                        row.put("resourceId", p.getResourceId());
                        row.put("resourceName", StringUtils.defaultIfBlank(p.getResourceName(), p.getResourceId()));
                        row.put("resourceType", p.getResourceType());
                        row.put("compartmentId", p.getCompartmentId());
                        row.put("region", p.getRegion());
                        row.put("lifecycleState", p.getLifecycleState() != null ? p.getLifecycleState().getValue() : null);
                        row.put("lifecycleDetail", detailVal);
                        row.put("labels", p.getLabels() != null ? p.getLabels() : Collections.emptyList());
                        row.put("timeFirstDetected", formatDate(p.getTimeFirstDetected()));
                        row.put("timeLastDetected", formatDate(p.getTimeLastDetected()));
                        problemRows.add(row);
                    }
                } catch (Exception e) {
                    log.warn("查询 Cloud Guard 风险列表失败 tenantId={}: {}", tenantId, e.getMessage());
                    warnings.add("风险列表读取失败: " + safeMessage(e));
                }
            }

            Collections.sort(problemRows, new Comparator<Map<String, Object>>() {
                @Override
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    int rCmp = Integer.compare(
                            riskRank(String.valueOf(a.get("riskLevel"))),
                            riskRank(String.valueOf(b.get("riskLevel"))));
                    if (rCmp != 0) return rCmp;
                    String ta = String.valueOf(a.get("timeLastDetected"));
                    String tb = String.valueOf(b.get("timeLastDetected"));
                    return tb.compareTo(ta);
                }
            });

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("enabled", enabled);
            summary.put("securityScore", securityScore);
            summary.put("securityRating", securityRating);
            summary.put("totalProblems", problemRows.size());
            summary.put("openCount", openCount);
            summary.put("criticalCount", criticalCount);
            summary.put("highCount", highCount);
            summary.put("mediumCount", mediumCount);
            summary.put("lowCount", lowCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("homeRegion", homeRegion);
            result.put("reportingRegion", reportingRegion);
            result.put("summary", summary);
            result.put("problems", problemRows);
            result.put("warnings", warnings);
            return result;
        });
    }

    public Map<String, Object> getProblemDetail(Long tenantId, String problemId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeProblemId = requireText(problemId, "problemId 不能为空");

        return withCloudGuard(tenant, (client, homeRegion) -> {
            switchToReportingRegion(client, tenancyId, homeRegion);
            GetProblemResponse resp = client.getProblem(GetProblemRequest.builder()
                    .problemId(safeProblemId)
                    .build());
            Problem p = resp.getProblem();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", p.getId());
            out.put("detectorRuleId", p.getDetectorRuleId());
            out.put("detectorId", p.getDetectorId() != null ? p.getDetectorId().getValue() : null);
            out.put("riskLevel", p.getRiskLevel() != null ? p.getRiskLevel().getValue() : "LOW");
            out.put("riskScore", p.getRiskScore());
            out.put("resourceId", p.getResourceId());
            out.put("resourceName", StringUtils.defaultIfBlank(p.getResourceName(), p.getResourceId()));
            out.put("resourceType", p.getResourceType());
            out.put("region", p.getRegion());
            out.put("compartmentId", p.getCompartmentId());
            out.put("lifecycleState", p.getLifecycleState() != null ? p.getLifecycleState().getValue() : null);
            out.put("lifecycleDetail", p.getLifecycleDetail() != null ? p.getLifecycleDetail().getValue() : null);
            out.put("description", p.getDescription());
            out.put("recommendation", p.getRecommendation());
            out.put("labels", p.getLabels() != null ? p.getLabels() : Collections.emptyList());
            out.put("additionalDetails", p.getAdditionalDetails() != null ? p.getAdditionalDetails() : Collections.emptyMap());
            out.put("timeFirstDetected", formatDate(p.getTimeFirstDetected()));
            out.put("timeLastDetected", formatDate(p.getTimeLastDetected()));
            return out;
        });
    }

    public Map<String, Object> updateProblemStatus(Long tenantId, String problemId, String status, String comment) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeProblemId = requireText(problemId, "problemId 不能为空");
        ProblemLifecycleDetail targetStatus = parseMutableStatus(status);

        return withCloudGuard(tenant, (client, homeRegion) -> {
            switchToReportingRegion(client, tenancyId, homeRegion);
            UpdateProblemStatusDetails.Builder details = UpdateProblemStatusDetails.builder()
                    .status(targetStatus);
            if (StringUtils.isNotBlank(comment)) {
                details.comment(comment.trim());
            }
            UpdateProblemStatusResponse resp = client.updateProblemStatus(UpdateProblemStatusRequest.builder()
                    .problemId(safeProblemId)
                    .updateProblemStatusDetails(details.build())
                    .build());
            Problem updated = resp != null ? resp.getProblem() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", updated != null ? updated.getId() : safeProblemId);
            out.put("lifecycleDetail", updated != null && updated.getLifecycleDetail() != null
                    ? updated.getLifecycleDetail().getValue()
                    : targetStatus.getValue());
            out.put("lifecycleState", updated != null && updated.getLifecycleState() != null
                    ? updated.getLifecycleState().getValue()
                    : null);
            return out;
        });
    }

    private List<ProblemSummary> listAllProblems(
            CloudGuard client,
            String tenancyId,
            RiskLevel riskLevel,
            ProblemLifecycleDetail lifecycleDetail) {
        List<ProblemSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListProblemsRequest.Builder req = ListProblemsRequest.builder()
                    .compartmentId(tenancyId)
                    .compartmentIdInSubtree(true)
                    .accessLevel(ListProblemsRequest.AccessLevel.Accessible)
                    .limit(100)
                    .page(page);
            if (riskLevel != null) {
                req.riskLevel(riskLevel.getValue());
            }
            if (lifecycleDetail != null) {
                req.lifecycleDetail(lifecycleDetail);
            } else {
                req.lifecycleState(ProblemLifecycleState.Active);
            }
            ListProblemsResponse resp = client.listProblems(req.build());
            if (resp != null && resp.getProblemCollection() != null
                    && resp.getProblemCollection().getItems() != null) {
                all.addAll(resp.getProblemCollection().getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 3);
        return all;
    }

    private void switchToReportingRegion(CloudGuard client, String tenancyId, String homeRegion) {
        try {
            GetConfigurationResponse cfgResp = client.getConfiguration(GetConfigurationRequest.builder()
                    .compartmentId(tenancyId)
                    .build());
            if (cfgResp != null && cfgResp.getConfiguration() != null
                    && StringUtils.isNotBlank(cfgResp.getConfiguration().getReportingRegion())) {
                client.setRegion(cfgResp.getConfiguration().getReportingRegion().trim());
                return;
            }
        } catch (Exception e) {
            log.debug("解析 Cloud Guard reportingRegion 回退主区域: {}", e.getMessage());
        }
        if (StringUtils.isNotBlank(homeRegion)) {
            client.setRegion(homeRegion);
        }
    }

    private <R> R withCloudGuard(Tenant tenant, BiFunction<CloudGuard, String, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        CloudGuard client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String homeRegion = homeRegionResolver.apply(tenant, provider);
            client = cloudGuardClientFactory.apply(provider);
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
            log.debug("查询 Cloud Guard 主区域回退本地字段 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        if (StringUtils.isNotBlank(tenant.getRegionEn())) return tenant.getRegionEn().trim();
        String code = RegionEnum.getCodeByName(tenant.getRegion());
        if (StringUtils.isNotBlank(code)) return code;
        if (StringUtils.isNotBlank(tenant.getRegion())) return tenant.getRegion().trim();
        return "us-ashburn-1";
    }

    private static RiskLevel parseOptionalRiskLevel(String raw) {
        String val = StringUtils.trimToNull(raw);
        if (val == null || "ALL".equalsIgnoreCase(val)) return null;
        for (RiskLevel rl : RiskLevel.values()) {
            if (rl != RiskLevel.UnknownEnumValue && (rl.getValue().equalsIgnoreCase(val) || rl.name().equalsIgnoreCase(val))) {
                return rl;
            }
        }
        throw new IllegalArgumentException("不支持的风险等级筛选: " + raw);
    }

    private static ProblemLifecycleDetail parseOptionalLifecycleDetail(String raw) {
        String val = StringUtils.trimToNull(raw);
        if (val == null || "ALL".equalsIgnoreCase(val)) return null;
        for (ProblemLifecycleDetail d : ProblemLifecycleDetail.values()) {
            if (d != ProblemLifecycleDetail.UnknownEnumValue && (d.getValue().equalsIgnoreCase(val) || d.name().equalsIgnoreCase(val))) {
                return d;
            }
        }
        throw new IllegalArgumentException("不支持的问题状态筛选: " + raw);
    }

    private static ProblemLifecycleDetail parseMutableStatus(String raw) {
        String val = requireText(raw, "目标状态不能为空");
        if ("OPEN".equalsIgnoreCase(val)) return ProblemLifecycleDetail.Open;
        if ("RESOLVED".equalsIgnoreCase(val)) return ProblemLifecycleDetail.Resolved;
        if ("DISMISSED".equalsIgnoreCase(val)) return ProblemLifecycleDetail.Dismissed;
        throw new IllegalArgumentException("仅支持将风险状态更新为 OPEN、RESOLVED 或 DISMISSED");
    }

    private static int riskRank(String riskLevel) {
        if ("CRITICAL".equalsIgnoreCase(riskLevel)) return 1;
        if ("HIGH".equalsIgnoreCase(riskLevel)) return 2;
        if ("MEDIUM".equalsIgnoreCase(riskLevel)) return 3;
        if ("LOW".equalsIgnoreCase(riskLevel)) return 4;
        return 5;
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) throw new IllegalArgumentException("tenantId 不能为空");
        Tenant tenant = tenantRepository.findById(tenantId).orElse(null);
        if (tenant == null) throw new IllegalArgumentException("租户不存在: " + tenantId);
        if (StringUtils.isNotBlank(permission)) OciPermissions.require(tenant, permission);
        return tenant;
    }

    private static String requireTenancyId(Tenant tenant) {
        String id = StringUtils.trimToNull(tenant.getTenancy());
        if (id == null) throw new IllegalArgumentException("租户缺少 Tenancy OCID");
        return id;
    }

    private static String requireText(String value, String message) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) throw new IllegalArgumentException(message);
        return trimmed;
    }

    private static String safeMessage(Exception e) {
        return (e != null && StringUtils.isNotBlank(e.getMessage())) ? e.getMessage() : "未知错误";
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 CloudGuard 客户端异常: {}", e.getMessage());
        }
    }

    private static String formatDate(Date date) {
        if (date == null) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }
}
