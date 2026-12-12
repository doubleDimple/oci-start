package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.ons.NotificationControlPlane;
import com.oracle.bmc.ons.NotificationControlPlaneClient;
import com.oracle.bmc.ons.NotificationDataPlane;
import com.oracle.bmc.ons.NotificationDataPlaneClient;
import com.oracle.bmc.ons.model.CreateSubscriptionDetails;
import com.oracle.bmc.ons.model.CreateTopicDetails;
import com.oracle.bmc.ons.model.MessageDetails;
import com.oracle.bmc.ons.model.NotificationTopic;
import com.oracle.bmc.ons.model.NotificationTopicSummary;
import com.oracle.bmc.ons.model.PublishResult;
import com.oracle.bmc.ons.model.Subscription;
import com.oracle.bmc.ons.model.SubscriptionSummary;
import com.oracle.bmc.ons.requests.CreateSubscriptionRequest;
import com.oracle.bmc.ons.requests.CreateTopicRequest;
import com.oracle.bmc.ons.requests.DeleteSubscriptionRequest;
import com.oracle.bmc.ons.requests.DeleteTopicRequest;
import com.oracle.bmc.ons.requests.ListSubscriptionsRequest;
import com.oracle.bmc.ons.requests.ListTopicsRequest;
import com.oracle.bmc.ons.requests.PublishMessageRequest;
import com.oracle.bmc.ons.requests.ResendSubscriptionConfirmationRequest;
import com.oracle.bmc.ons.responses.CreateSubscriptionResponse;
import com.oracle.bmc.ons.responses.CreateTopicResponse;
import com.oracle.bmc.ons.responses.ListSubscriptionsResponse;
import com.oracle.bmc.ons.responses.ListTopicsResponse;
import com.oracle.bmc.ons.responses.PublishMessageResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI Notifications (ONS) 通知主题与订阅管理服务：
 * - 管理当前区域内的 ONS Topic（供云监控 Alarm 与 Events 规则直接引用）
 * - 管理 Topic 下的 Email / Custom HTTPS / Slack 等订阅与重发确认
 * - 支持一键发送测试通知验证送达链路
 */
@Slf4j
@Service
public class OciOnsService {

    private static final Pattern SAFE_TOPIC_NAME = Pattern.compile("^[A-Za-z0-9_-]{1,256}$");
    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Set<String> ALLOWED_PROTOCOLS = new HashSet<>(
            Arrays.asList("EMAIL", "CUSTOM_HTTPS", "SLACK", "PAGERDUTY", "ORACLE_FUNCTIONS"));

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, NotificationControlPlane> cpClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, NotificationDataPlane> dpClientFactory;

    @Autowired
    public OciOnsService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> NotificationControlPlaneClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> NotificationDataPlaneClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciOnsService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, NotificationControlPlane> cpClientFactory,
            Function<SimpleAuthenticationDetailsProvider, NotificationDataPlane> dpClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.cpClientFactory = cpClientFactory;
        this.dpClientFactory = dpClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        NotificationControlPlane cpClient = null;
        NotificationDataPlane dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            cpClient = cpClientFactory.apply(provider);
            dpClient = dpClientFactory.apply(provider);

            List<String> warnings = new ArrayList<>();
            List<NotificationTopicSummary> rawTopics = listAllTopics(cpClient, tenancyId);

            Map<String, List<Map<String, Object>>> subsByTopic = new HashMap<>();
            int activeSubs = 0;
            int pendingSubs = 0;
            try {
                List<SubscriptionSummary> rawSubs = listAllSubscriptions(dpClient, tenancyId);
                for (SubscriptionSummary sub : rawSubs) {
                    if (sub.getLifecycleState() == SubscriptionSummary.LifecycleState.Deleted) {
                        continue;
                    }
                    if (sub.getLifecycleState() == SubscriptionSummary.LifecycleState.Active) {
                        activeSubs++;
                    } else if (sub.getLifecycleState() == SubscriptionSummary.LifecycleState.Pending) {
                        pendingSubs++;
                    }
                    Map<String, Object> subRow = new LinkedHashMap<>();
                    subRow.put("id", sub.getId());
                    subRow.put("topicId", sub.getTopicId());
                    subRow.put("protocol", sub.getProtocol());
                    subRow.put("endpoint", sub.getEndpoint());
                    subRow.put("lifecycleState", sub.getLifecycleState() != null ? sub.getLifecycleState().getValue() : null);
                    subRow.put("createdTime", sub.getCreatedTime() != null ? formatDate(new Date(sub.getCreatedTime())) : null);

                    List<Map<String, Object>> bucket = subsByTopic.get(sub.getTopicId());
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        subsByTopic.put(sub.getTopicId(), bucket);
                    }
                    bucket.add(subRow);
                }
            } catch (Exception e) {
                log.warn("查询 ONS 订阅列表失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("订阅列表加载失败: " + safeMessage(e));
            }

            List<Map<String, Object>> topicRows = new ArrayList<>();
            for (NotificationTopicSummary topic : rawTopics) {
                if (topic.getLifecycleState() == NotificationTopicSummary.LifecycleState.Deleting) {
                    continue;
                }
                List<Map<String, Object>> subs = subsByTopic.get(topic.getTopicId());
                if (subs == null) subs = new ArrayList<>();

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("topicId", topic.getTopicId());
                row.put("name", topic.getName());
                row.put("description", topic.getDescription());
                row.put("compartmentId", topic.getCompartmentId());
                row.put("apiEndpoint", topic.getApiEndpoint());
                row.put("lifecycleState", topic.getLifecycleState() != null ? topic.getLifecycleState().getValue() : null);
                row.put("timeCreated", formatDate(topic.getTimeCreated()));
                row.put("subscriptionCount", subs.size());
                row.put("subscriptions", subs);
                topicRows.add(row);
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalTopics", topicRows.size());
            summary.put("activeSubscriptions", activeSubs);
            summary.put("pendingSubscriptions", pendingSubs);
            summary.put("totalSubscriptions", activeSubs + pendingSubs);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("summary", summary);
            result.put("topics", topicRows);
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(dpClient);
            closeQuietly(cpClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> createTopic(Long tenantId, String name, String description) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeName = requireText(name, "Topic 名称不能为空");
        if (!SAFE_TOPIC_NAME.matcher(safeName).matches()) {
            throw new IllegalArgumentException("Topic 名称仅允许字母、数字、下划线和短横线");
        }

        TenantProxyBinder.applyForTenant(tenant);
        NotificationControlPlane cpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            cpClient = cpClientFactory.apply(provider);
            CreateTopicResponse resp = cpClient.createTopic(CreateTopicRequest.builder()
                    .createTopicDetails(CreateTopicDetails.builder()
                            .compartmentId(tenancyId)
                            .name(safeName)
                            .description(StringUtils.trimToNull(description))
                            .build())
                    .build());
            NotificationTopic created = resp.getNotificationTopic();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("topicId", created.getTopicId());
            out.put("name", created.getName());
            out.put("description", created.getDescription());
            return out;
        } finally {
            closeQuietly(cpClient);
            TenantProxyBinder.clear();
        }
    }

    public void deleteTopic(Long tenantId, String topicId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeTopicId = requireText(topicId, "topicId 不能为空");

        TenantProxyBinder.applyForTenant(tenant);
        NotificationControlPlane cpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            cpClient = cpClientFactory.apply(provider);
            cpClient.deleteTopic(DeleteTopicRequest.builder().topicId(safeTopicId).build());
        } finally {
            closeQuietly(cpClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> createSubscription(Long tenantId, String topicId, String protocol, String endpoint) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeTopicId = requireText(topicId, "topicId 不能为空");
        String safeProtocol = normalizeProtocol(protocol);
        String safeEndpoint = validateEndpoint(safeProtocol, endpoint);

        TenantProxyBinder.applyForTenant(tenant);
        NotificationDataPlane dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            dpClient = dpClientFactory.apply(provider);
            CreateSubscriptionResponse resp = dpClient.createSubscription(CreateSubscriptionRequest.builder()
                    .createSubscriptionDetails(CreateSubscriptionDetails.builder()
                            .compartmentId(tenancyId)
                            .topicId(safeTopicId)
                            .protocol(safeProtocol)
                            .endpoint(safeEndpoint)
                            .build())
                    .build());
            Subscription sub = resp.getSubscription();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", sub.getId());
            out.put("topicId", sub.getTopicId());
            out.put("protocol", sub.getProtocol());
            out.put("endpoint", sub.getEndpoint());
            out.put("lifecycleState", sub.getLifecycleState() != null ? sub.getLifecycleState().getValue() : null);
            return out;
        } finally {
            closeQuietly(dpClient);
            TenantProxyBinder.clear();
        }
    }

    public void resendConfirmation(Long tenantId, String subscriptionId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeSubId = requireText(subscriptionId, "subscriptionId 不能为空");

        TenantProxyBinder.applyForTenant(tenant);
        NotificationDataPlane dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            dpClient = dpClientFactory.apply(provider);
            dpClient.resendSubscriptionConfirmation(ResendSubscriptionConfirmationRequest.builder()
                    .id(safeSubId)
                    .build());
        } finally {
            closeQuietly(dpClient);
            TenantProxyBinder.clear();
        }
    }

    public void deleteSubscription(Long tenantId, String subscriptionId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeSubId = requireText(subscriptionId, "subscriptionId 不能为空");

        TenantProxyBinder.applyForTenant(tenant);
        NotificationDataPlane dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            dpClient = dpClientFactory.apply(provider);
            dpClient.deleteSubscription(DeleteSubscriptionRequest.builder()
                    .subscriptionId(safeSubId)
                    .build());
        } finally {
            closeQuietly(dpClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> publishMessage(Long tenantId, String topicId, String title, String body) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeTopicId = requireText(topicId, "topicId 不能为空");
        String safeBody = requireText(body, "消息内容不能为空");
        String safeTitle = StringUtils.defaultIfBlank(StringUtils.trimToNull(title), "OCI-Start Test Notification");

        TenantProxyBinder.applyForTenant(tenant);
        NotificationDataPlane dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            dpClient = dpClientFactory.apply(provider);
            PublishMessageResponse resp = dpClient.publishMessage(PublishMessageRequest.builder()
                    .topicId(safeTopicId)
                    .messageDetails(MessageDetails.builder()
                            .title(safeTitle)
                            .body(safeBody)
                            .build())
                    .build());
            PublishResult pr = resp != null ? resp.getPublishResult() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("topicId", safeTopicId);
            out.put("messageId", pr != null ? pr.getMessageId() : null);
            out.put("timestamp", pr != null ? formatDate(pr.getTimeStamp()) : null);
            return out;
        } finally {
            closeQuietly(dpClient);
            TenantProxyBinder.clear();
        }
    }

    private List<NotificationTopicSummary> listAllTopics(NotificationControlPlane cpClient, String tenancyId) {
        List<NotificationTopicSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListTopicsResponse resp = cpClient.listTopics(ListTopicsRequest.builder()
                    .compartmentId(tenancyId)
                    .limit(50)
                    .page(page)
                    .build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    private List<SubscriptionSummary> listAllSubscriptions(NotificationDataPlane dpClient, String tenancyId) {
        List<SubscriptionSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListSubscriptionsResponse resp = dpClient.listSubscriptions(ListSubscriptionsRequest.builder()
                    .compartmentId(tenancyId)
                    .limit(50)
                    .page(page)
                    .build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    private static String normalizeProtocol(String raw) {
        String val = requireText(raw, "订阅协议不能为空").toUpperCase(Locale.ROOT);
        if (!ALLOWED_PROTOCOLS.contains(val)) {
            throw new IllegalArgumentException("不支持的订阅协议: " + raw);
        }
        return val;
    }

    private static String validateEndpoint(String protocol, String rawEndpoint) {
        String endpoint = requireText(rawEndpoint, "订阅目标地址不能为空");
        if ("EMAIL".equals(protocol)) {
            if (!SIMPLE_EMAIL.matcher(endpoint).matches()) {
                throw new IllegalArgumentException("无效的邮箱地址: " + endpoint);
            }
        } else if ("CUSTOM_HTTPS".equals(protocol) || "SLACK".equals(protocol) || "PAGERDUTY".equals(protocol)) {
            if (!endpoint.toLowerCase(Locale.ROOT).startsWith("https://")) {
                throw new IllegalArgumentException(protocol + " 协议的目标地址必须以 https:// 开头");
            }
        }
        return endpoint;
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
            log.debug("关闭 OCI ONS 客户端异常: {}", e.getMessage());
        }
    }

    private static String formatDate(Date date) {
        if (date == null) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }
}
