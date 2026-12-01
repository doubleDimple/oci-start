package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.limits.Limits;
import com.oracle.bmc.limits.LimitsClient;
import com.oracle.bmc.limits.model.LimitValueSummary;
import com.oracle.bmc.limits.requests.ListLimitValuesRequest;
import com.oracle.bmc.limitsincrease.LimitsIncrease;
import com.oracle.bmc.limitsincrease.LimitsIncreaseClient;
import com.oracle.bmc.limitsincrease.model.CreateLimitsIncreaseItemRequestDetails;
import com.oracle.bmc.limitsincrease.model.CreateLimitsIncreaseRequestDetails;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseItemQuestionRequest;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseItemRequest;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseQuestionSummary;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequest;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequestComment;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequestSummary;
import com.oracle.bmc.limitsincrease.requests.CancelLimitsIncreaseRequestRequest;
import com.oracle.bmc.limitsincrease.requests.CreateLimitsIncreaseRequestRequest;
import com.oracle.bmc.limitsincrease.requests.GetLimitsIncreaseRequestRequest;
import com.oracle.bmc.limitsincrease.requests.ListLimitsIncreaseQuestionsRequest;
import com.oracle.bmc.limitsincrease.requests.ListLimitsIncreaseRequestsRequest;
import com.oracle.bmc.limitsincrease.responses.CreateLimitsIncreaseRequestResponse;
import com.oracle.bmc.limitsincrease.responses.GetLimitsIncreaseRequestResponse;
import com.oracle.bmc.limitsincrease.responses.ListLimitsIncreaseQuestionsResponse;
import com.oracle.bmc.limitsincrease.responses.ListLimitsIncreaseRequestsResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI 服务配额提额与申请扩区 (Limits Increase API) 服务：
 * - 查询当前已订阅区域数与区域订阅上限 (regions / subscribed-region-count)
 * - 拉取官方提额单历史记录、审批进度与官方回复评论
 * - 动态拉取指定服务/限额的官方必填问卷 (ListLimitsIncreaseQuestions)
 * - 一键提交扩区或常用服务配额提额申请 (CreateLimitsIncreaseRequest)
 * - 支持撤销待审批的提额申请 (CancelLimitsIncreaseRequest)
 */
@Slf4j
@Service
public class OciLimitsIncreaseService {

    public static final String REGIONS_SERVICE_NAME = "regions";
    public static final String SUBSCRIBED_REGION_LIMIT_NAME = "subscribed-region-count";

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.-]{1,120}$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, LimitsIncrease> limitsIncreaseClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Limits> limitsClientFactory;

    @Autowired
    public OciLimitsIncreaseService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> LimitsIncreaseClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> IdentityClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> LimitsClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciLimitsIncreaseService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, LimitsIncrease> limitsIncreaseClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Limits> limitsClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.limitsIncreaseClientFactory = limitsIncreaseClientFactory;
        this.identityClientFactory = identityClientFactory;
        this.limitsClientFactory = limitsClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        Identity identityClient = null;
        Limits limitsClient = null;
        LimitsIncrease increaseClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            identityClient = identityClientFactory.apply(provider);
            limitsClient = limitsClientFactory.apply(provider);
            increaseClient = limitsIncreaseClientFactory.apply(provider);

            RegionMeta regionMeta = resolveRegionMeta(tenant, identityClient, tenancyId);
            if (StringUtils.isNotBlank(regionMeta.homeRegion)) {
                increaseClient.setRegion(regionMeta.homeRegion);
                limitsClient.setRegion(regionMeta.homeRegion);
            }

            Long currentRegionLimit = fetchSubscribedRegionLimit(limitsClient, tenancyId);

            List<LimitsIncreaseRequestSummary> rawRequests = Collections.emptyList();
            String requestsWarning = null;
            try {
                ListLimitsIncreaseRequestsResponse resp = increaseClient.listLimitsIncreaseRequests(
                        ListLimitsIncreaseRequestsRequest.builder()
                                .compartmentId(tenancyId)
                                .sortBy(ListLimitsIncreaseRequestsRequest.SortBy.TimeCreated)
                                .sortOrder(ListLimitsIncreaseRequestsRequest.SortOrder.Desc)
                                .limit(50)
                                .build()
                );
                if (resp != null
                        && resp.getLimitsIncreaseRequestCollection() != null
                        && resp.getLimitsIncreaseRequestCollection().getItems() != null) {
                    rawRequests = resp.getLimitsIncreaseRequestCollection().getItems();
                }
            } catch (Exception e) {
                log.warn("查询配额提额申请列表失败 tenantId={}: {}", tenantId, e.getMessage());
                requestsWarning = translateHint(e.getMessage());
            }

            int inProgressCount = 0;
            int succeededCount = 0;
            int failedCount = 0;
            int canceledCount = 0;
            List<Map<String, Object>> requests = new ArrayList<>(rawRequests.size());
            for (LimitsIncreaseRequestSummary item : rawRequests) {
                String state = item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "";
                if ("ACCEPTED".equalsIgnoreCase(state) || "IN_PROGRESS".equalsIgnoreCase(state)) {
                    inProgressCount++;
                } else if ("SUCCEEDED".equalsIgnoreCase(state) || "PARTIALLY_SUCCEEDED".equalsIgnoreCase(state)) {
                    succeededCount++;
                } else if ("FAILED".equalsIgnoreCase(state)) {
                    failedCount++;
                } else if ("CANCELED".equalsIgnoreCase(state)) {
                    canceledCount++;
                }
                requests.add(serializeSummary(item));
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("subscribedRegionCount", regionMeta.subscribedRegions.size());
            summary.put("currentRegionLimit", currentRegionLimit);
            summary.put("totalRequests", requests.size());
            summary.put("inProgressCount", inProgressCount);
            summary.put("succeededCount", succeededCount);
            summary.put("failedCount", failedCount);
            summary.put("canceledCount", canceledCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("homeRegion", regionMeta.homeRegion);
            result.put("homeRegionLabel", regionMeta.homeRegionLabel);
            result.put("canManage", OciPermissions.allows(tenant, "REGION_SUBSCRIBE"));
            result.put("subscribedRegions", regionMeta.subscribedRegions);
            result.put("summary", summary);
            result.put("requests", requests);
            result.put("warning", requestsWarning);
            return result;
        } finally {
            closeQuietly(increaseClient);
            closeQuietly(limitsClient);
            closeQuietly(identityClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> listQuestions(Long tenantId, String serviceName, String limitName) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String svc = requireSafeIdentifier(serviceName, "服务名称");
        String lim = StringUtils.trimToNull(limitName);
        if (lim != null && !SAFE_IDENTIFIER.matcher(lim).matches()) {
            throw new IllegalArgumentException("无效的限额名称");
        }

        return withHomeLimitsIncrease(tenant, tenancyId, (client, homeRegion) -> {
            ListLimitsIncreaseQuestionsRequest.Builder req = ListLimitsIncreaseQuestionsRequest.builder()
                    .compartmentId(tenancyId)
                    .serviceName(svc)
                    .limit(50);
            if (lim != null) {
                req.limitName(lim);
            }
            ListLimitsIncreaseQuestionsResponse resp = client.listLimitsIncreaseQuestions(req.build());
            List<LimitsIncreaseQuestionSummary> items = (resp != null
                    && resp.getLimitsIncreaseQuestionCollection() != null
                    && resp.getLimitsIncreaseQuestionCollection().getItems() != null)
                    ? resp.getLimitsIncreaseQuestionCollection().getItems()
                    : Collections.emptyList();

            List<Map<String, Object>> questions = new ArrayList<>(items.size());
            for (LimitsIncreaseQuestionSummary q : items) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", q.getId());
                row.put("service", q.getService());
                row.put("limitName", q.getLimitName());
                row.put("questionText", q.getQuestionText());
                row.put("questionType", q.getQuestionType() != null ? q.getQuestionType().getValue() : "TEXT");
                row.put("options", q.getOptions() != null ? q.getOptions() : Collections.emptyMap());
                row.put("isRequired", Boolean.TRUE.equals(q.getIsRequired()));
                questions.add(row);
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("homeRegion", homeRegion);
            out.put("serviceName", svc);
            out.put("limitName", lim);
            out.put("questions", questions);
            return out;
        });
    }

    public Map<String, Object> getRequestDetail(Long tenantId, String requestId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String id = requireText(requestId, "申请单 OCID 不能为空");

        return withHomeLimitsIncrease(tenant, tenancyId, (client, homeRegion) -> {
            GetLimitsIncreaseRequestResponse resp = client.getLimitsIncreaseRequest(
                    GetLimitsIncreaseRequestRequest.builder()
                            .limitsIncreaseRequestId(id)
                            .build()
            );
            return serializeDetail(resp.getLimitsIncreaseRequest());
        });
    }

    public Map<String, Object> createRequest(
            Long tenantId,
            String displayName,
            String serviceName,
            String limitName,
            String targetRegion,
            String scope,
            Long requestedValue,
            String justification,
            List<Map<String, String>> questionnaireResponses) {
        Tenant tenant = requireTenant(tenantId, "REGION_SUBSCRIBE");
        String tenancyId = requireTenancyId(tenant);

        final String svc = StringUtils.defaultIfBlank(StringUtils.trimToNull(serviceName), REGIONS_SERVICE_NAME);
        final String lim = StringUtils.defaultIfBlank(StringUtils.trimToNull(limitName), SUBSCRIBED_REGION_LIMIT_NAME);
        requireSafeIdentifier(svc, "服务名称");
        requireSafeIdentifier(lim, "限额名称");

        if (requestedValue == null || requestedValue <= 0 || requestedValue > 100000L) {
            throw new IllegalArgumentException("申请的目标限额数值必须大于 0");
        }
        final String reason = requireText(justification, "请填写申请理由（建议使用英文描述业务需求）");
        final String title = StringUtils.defaultIfBlank(
                StringUtils.trimToNull(displayName),
                REGIONS_SERVICE_NAME.equals(svc) ? "Subscribed Region Limit Increase" : ("Limit Increase: " + lim)
        );
        final String cleanScope = StringUtils.trimToNull(scope);

        final List<LimitsIncreaseItemQuestionRequest> answers = new ArrayList<>();
        if (questionnaireResponses != null) {
            for (Map<String, String> entry : questionnaireResponses) {
                if (entry == null) {
                    continue;
                }
                String qid = StringUtils.trimToNull(entry.get("id"));
                String ans = StringUtils.trimToNull(entry.get("answer"));
                if (qid != null && ans != null) {
                    answers.add(LimitsIncreaseItemQuestionRequest.builder()
                            .id(qid)
                            .questionResponse(ans)
                            .build());
                }
            }
        }

        return withHomeLimitsIncrease(tenant, tenancyId, (client, homeRegion) -> {
            String resolvedRegion = resolveRegionCode(targetRegion);
            if (StringUtils.isBlank(resolvedRegion)) {
                resolvedRegion = homeRegion;
            }

            CreateLimitsIncreaseItemRequestDetails.Builder itemBuilder = CreateLimitsIncreaseItemRequestDetails.builder()
                    .serviceName(svc)
                    .limitName(lim)
                    .region(resolvedRegion)
                    .value(requestedValue);
            if (cleanScope != null) {
                itemBuilder.scope(cleanScope);
            }
            if (!answers.isEmpty()) {
                itemBuilder.questionnaireResponse(answers);
            }

            CreateLimitsIncreaseRequestDetails details = CreateLimitsIncreaseRequestDetails.builder()
                    .compartmentId(tenancyId)
                    .displayName(title)
                    .justification(reason)
                    .limitsIncreaseItemRequests(Collections.singletonList(itemBuilder.build()))
                    .build();

            CreateLimitsIncreaseRequestResponse resp = client.createLimitsIncreaseRequest(
                    CreateLimitsIncreaseRequestRequest.builder()
                            .createLimitsIncreaseRequestDetails(details)
                            .build()
            );
            log.info("已提交 OCI 配额提额申请 tenantId={}, homeRegion={}, service={}, limit={}, value={}, requestId={}",
                    tenantId, homeRegion, svc, lim, requestedValue,
                    resp.getLimitsIncreaseRequest() != null ? resp.getLimitsIncreaseRequest().getId() : null);
            return serializeDetail(resp.getLimitsIncreaseRequest());
        });
    }

    public Map<String, Object> cancelRequest(Long tenantId, String requestId) {
        Tenant tenant = requireTenant(tenantId, "REGION_SUBSCRIBE");
        String tenancyId = requireTenancyId(tenant);
        String id = requireText(requestId, "申请单 OCID 不能为空");

        return withHomeLimitsIncrease(tenant, tenancyId, (client, homeRegion) -> {
            client.cancelLimitsIncreaseRequest(CancelLimitsIncreaseRequestRequest.builder()
                    .limitsIncreaseRequestId(id)
                    .build());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("lifecycleState", "CANCELED");
            return out;
        });
    }

    private RegionMeta resolveRegionMeta(Tenant tenant, Identity identityClient, String tenancyId) {
        String homeRegion = resolveRegionCode(tenant.getRegion());
        List<Map<String, Object>> subs = new ArrayList<>();
        try {
            List<RegionSubscription> rawSubs = identityClient.listRegionSubscriptions(
                    ListRegionSubscriptionsRequest.builder().tenancyId(tenancyId).build()
            ).getItems();
            if (rawSubs != null) {
                for (RegionSubscription sub : rawSubs) {
                    if (sub == null || StringUtils.isBlank(sub.getRegionName())) {
                        continue;
                    }
                    String code = sub.getRegionName().trim();
                    boolean isHome = Boolean.TRUE.equals(sub.getIsHomeRegion());
                    if (isHome) {
                        homeRegion = code;
                    }
                    String zhName = RegionEnum.getNameByCode(code);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("regionName", code);
                    row.put("regionKey", sub.getRegionKey());
                    row.put("regionLabel", StringUtils.isNotBlank(zhName) ? zhName : code);
                    row.put("isHomeRegion", isHome);
                    row.put("status", sub.getStatus() != null ? sub.getStatus().getValue() : "READY");
                    subs.add(row);
                }
            }
        } catch (Exception e) {
            log.debug("查询区域订阅失败 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        String zhHome = RegionEnum.getNameByCode(homeRegion);
        return new RegionMeta(homeRegion, StringUtils.isNotBlank(zhHome) ? zhHome : homeRegion, subs);
    }

    private Long fetchSubscribedRegionLimit(Limits limitsClient, String tenancyId) {
        try {
            List<LimitValueSummary> items = limitsClient.listLimitValues(
                    ListLimitValuesRequest.builder()
                            .compartmentId(tenancyId)
                            .serviceName(REGIONS_SERVICE_NAME)
                            .name(SUBSCRIBED_REGION_LIMIT_NAME)
                            .build()
            ).getItems();
            if (items != null) {
                for (LimitValueSummary item : items) {
                    if (item != null && item.getValue() != null) {
                        return item.getValue();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查询 subscribed-region-count 限额失败: {}", e.getMessage());
        }
        return null;
    }

    private Map<String, Object> serializeSummary(LimitsIncreaseRequestSummary item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", item.getId());
        row.put("displayName", item.getDisplayName());
        row.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : null);
        row.put("itemsInRequest", item.getItemsInRequest());
        row.put("justification", item.getJustification());
        row.put("timeCreated", formatDate(item.getTimeCreated()));
        return row;
    }

    private Map<String, Object> serializeDetail(LimitsIncreaseRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (req == null) {
            return out;
        }
        out.put("id", req.getId());
        out.put("displayName", req.getDisplayName());
        out.put("compartmentId", req.getCompartmentId());
        out.put("lifecycleState", req.getLifecycleState() != null ? req.getLifecycleState().getValue() : null);
        out.put("justification", req.getJustification());
        out.put("timeCreated", formatDate(req.getTimeCreated()));
        out.put("timeUpdated", formatDate(req.getTimeUpdated()));
        out.put("timeResolution", formatDate(req.getTimeResolution()));

        List<Map<String, Object>> items = new ArrayList<>();
        if (req.getLimitsIncreaseItemRequests() != null) {
            for (LimitsIncreaseItemRequest it : req.getLimitsIncreaseItemRequests()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", it.getId());
                row.put("serviceName", it.getServiceName());
                row.put("limitName", it.getLimitName());
                row.put("region", it.getRegion());
                row.put("scope", it.getScope());
                row.put("currentValue", it.getCurrentValue());
                row.put("value", it.getValue());
                row.put("lifecycleState", it.getLifecycleState() != null ? it.getLifecycleState().getValue() : null);
                row.put("timeCreated", formatDate(it.getTimeCreated()));
                row.put("timeResolution", formatDate(it.getTimeResolution()));
                items.add(row);
            }
        }
        out.put("items", items);

        List<Map<String, Object>> comments = new ArrayList<>();
        if (req.getCustomerComments() != null) {
            for (LimitsIncreaseRequestComment c : req.getCustomerComments()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("message", c.getMessage());
                cm.put("senderType", c.getSenderType() != null ? c.getSenderType().getValue() : null);
                cm.put("timeCreated", formatDate(c.getTimeCreated()));
                comments.add(cm);
            }
        }
        out.put("comments", comments);
        return out;
    }

    private <R> R withHomeLimitsIncrease(Tenant tenant, String tenancyId, HomeLimitsAction<R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Identity identityClient = null;
        LimitsIncrease increaseClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            identityClient = identityClientFactory.apply(provider);
            increaseClient = limitsIncreaseClientFactory.apply(provider);

            RegionMeta meta = resolveRegionMeta(tenant, identityClient, tenancyId);
            if (StringUtils.isNotBlank(meta.homeRegion)) {
                increaseClient.setRegion(meta.homeRegion);
            }
            return action.execute(increaseClient, meta.homeRegion);
        } finally {
            closeQuietly(increaseClient);
            closeQuietly(identityClient);
            TenantProxyBinder.clear();
        }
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

    private static String requireSafeIdentifier(String value, String label) {
        String trimmed = requireText(value, label + "不能为空");
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("无效的" + label + ": " + trimmed);
        }
        return trimmed;
    }

    private static String resolveRegionCode(String rawRegion) {
        String trimmed = StringUtils.trimToEmpty(rawRegion);
        if (trimmed.isEmpty()) {
            return "";
        }
        String code = RegionEnum.getRegionCode(trimmed);
        return StringUtils.isNotBlank(code) ? code : trimmed;
    }

    private static String translateHint(String rawMsg) {
        if (StringUtils.isBlank(rawMsg)) {
            return null;
        }
        if (rawMsg.contains("NotAuthorizedOrNotFound") || rawMsg.contains("404") || rawMsg.contains("403")) {
            return "当前账号暂无法读取配额提额列表（免费账号通常不支持扩区，或受限 API 缺少 limits-increase-requests 权限）";
        }
        return rawMsg;
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI LimitsIncrease 客户端异常: {}", e.getMessage());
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

    @FunctionalInterface
    private interface HomeLimitsAction<R> {
        R execute(LimitsIncrease client, String homeRegion);
    }

    private static final class RegionMeta {
        final String homeRegion;
        final String homeRegionLabel;
        final List<Map<String, Object>> subscribedRegions;

        RegionMeta(String homeRegion, String homeRegionLabel, List<Map<String, Object>> subscribedRegions) {
            this.homeRegion = homeRegion;
            this.homeRegionLabel = homeRegionLabel;
            this.subscribedRegions = subscribedRegions;
        }
    }
}
