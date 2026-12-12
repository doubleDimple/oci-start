package com.doubledimple.ociserver.service.oracle;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.events.Events;
import com.oracle.bmc.events.EventsClient;
import com.oracle.bmc.events.model.Action;
import com.oracle.bmc.events.model.ActionDetails;
import com.oracle.bmc.events.model.ActionDetailsList;
import com.oracle.bmc.events.model.CreateNotificationServiceActionDetails;
import com.oracle.bmc.events.model.CreateRuleDetails;
import com.oracle.bmc.events.model.NotificationServiceAction;
import com.oracle.bmc.events.model.Rule;
import com.oracle.bmc.events.model.RuleSummary;
import com.oracle.bmc.events.model.UpdateRuleDetails;
import com.oracle.bmc.events.requests.CreateRuleRequest;
import com.oracle.bmc.events.requests.DeleteRuleRequest;
import com.oracle.bmc.events.requests.GetRuleRequest;
import com.oracle.bmc.events.requests.ListRulesRequest;
import com.oracle.bmc.events.requests.UpdateRuleRequest;
import com.oracle.bmc.events.responses.CreateRuleResponse;
import com.oracle.bmc.events.responses.GetRuleResponse;
import com.oracle.bmc.events.responses.ListRulesResponse;
import com.oracle.bmc.events.responses.UpdateRuleResponse;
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

/**
 * OCI Events 云事件规则管理服务：
 * - 管理当前区域内的 Events Rule，并关联 ONS Notification Topic 实现事件实时推送
 * - 内置高频安全与运维模板（实例异常停机/回收、IAM 防盗监控、公网 IP/安全组变更、存储卷删除）
 * - 支持规则启停切换与删除
 */
@Slf4j
@Service
public class OciEventsService {

    private static final Map<String, EventTemplate> TEMPLATES = new LinkedHashMap<>();

    static {
        TEMPLATES.put("INSTANCE_LIFECYCLE", new EventTemplate(
                "INSTANCE_LIFECYCLE",
                "实例异常停机 / 终止 / 抢占中断",
                "Instance Stop / Terminate / Preemption",
                "监听计算实例停机、终止与抢占回收事件，第一时间发现机器异常。",
                "Detect compute instance stop, termination, and preemptible reclamation events.",
                "{\"eventType\":[\"com.oraclecloud.computeapi.instanceaction.end\",\"com.oraclecloud.computeapi.terminateinstance.end\",\"com.oraclecloud.computeapi.instancepreemptionaction\"]}"
        ));
        TEMPLATES.put("IAM_SECURITY", new EventTemplate(
                "IAM_SECURITY",
                "IAM 防盗监控（新建用户 / API Key / 策略）",
                "IAM Security (New User / API Key / Policy)",
                "监听新增用户、上传 API Key 及修改 IAM 策略操作，防范账号被盗。",
                "Alert when a new IAM user, API key, or policy change occurs in the tenancy.",
                "{\"eventType\":[\"com.oraclecloud.identitycontrolplane.createuser\",\"com.oraclecloud.identitycontrolplane.uploadapikey\",\"com.oraclecloud.identitycontrolplane.createpolicy\",\"com.oraclecloud.identitycontrolplane.updatepolicy\"]}"
        ));
        TEMPLATES.put("NETWORK_PUBLIC_IP", new EventTemplate(
                "NETWORK_PUBLIC_IP",
                "公网 IP 与安全列表变更",
                "Public IP & Security List Changes",
                "监听公网 IP 分配/释放及安全列表规则修改。",
                "Track public IP creation/deletion and VCN security list updates.",
                "{\"eventType\":[\"com.oraclecloud.virtualnetwork.createpublicip\",\"com.oraclecloud.virtualnetwork.deletepublicip\",\"com.oraclecloud.virtualnetwork.updatesecuritylist\"]}"
        ));
        TEMPLATES.put("BLOCK_STORAGE", new EventTemplate(
                "BLOCK_STORAGE",
                "块存储与引导卷删除告警",
                "Block & Boot Volume Deletion",
                "监听数据卷或引导卷删除事件，防误删数据。",
                "Alert whenever a block volume or boot volume is deleted.",
                "{\"eventType\":[\"com.oraclecloud.blockvolumes.deletevolume\",\"com.oraclecloud.blockvolumes.deletebootvolume\"]}"
        ));
    }

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Events> eventsClientFactory;

    @Autowired
    public OciEventsService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> EventsClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciEventsService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Events> eventsClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.eventsClientFactory = eventsClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        Events client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = eventsClientFactory.apply(provider);

            List<RuleSummary> rawRules = listAllRules(client, tenancyId);
            int enabledCount = 0;
            int disabledCount = 0;
            List<Map<String, Object>> ruleRows = new ArrayList<>();
            List<String> warnings = new ArrayList<>();

            for (RuleSummary summary : rawRules) {
                if (summary.getLifecycleState() == Rule.LifecycleState.Deleted) {
                    continue;
                }
                boolean enabled = Boolean.TRUE.equals(summary.getIsEnabled());
                if (enabled) enabledCount++;
                else disabledCount++;

                List<Map<String, Object>> actions = new ArrayList<>();
                try {
                    GetRuleResponse detailResp = client.getRule(GetRuleRequest.builder().ruleId(summary.getId()).build());
                    Rule detail = detailResp != null ? detailResp.getRule() : null;
                    if (detail != null && detail.getActions() != null && detail.getActions().getActions() != null) {
                        for (Action act : detail.getActions().getActions()) {
                            Map<String, Object> aRow = new LinkedHashMap<>();
                            aRow.put("id", act.getId());
                            aRow.put("isEnabled", act.getIsEnabled());
                            aRow.put("description", act.getDescription());
                            if (act instanceof NotificationServiceAction) {
                                aRow.put("actionType", "ONS");
                                aRow.put("topicId", ((NotificationServiceAction) act).getTopicId());
                            } else {
                                aRow.put("actionType", act.getClass().getSimpleName());
                            }
                            actions.add(aRow);
                        }
                    }
                } catch (Exception e) {
                    log.debug("读取事件规则详情失败 ruleId={}: {}", summary.getId(), e.getMessage());
                    warnings.add("部分规则动作详情读取受限: " + summary.getDisplayName());
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", summary.getId());
                row.put("displayName", summary.getDisplayName());
                row.put("description", summary.getDescription());
                row.put("compartmentId", summary.getCompartmentId());
                row.put("condition", summary.getCondition());
                row.put("isEnabled", enabled);
                row.put("lifecycleState", summary.getLifecycleState() != null ? summary.getLifecycleState().getValue() : null);
                row.put("timeCreated", formatDate(summary.getTimeCreated()));
                row.put("actions", actions);
                ruleRows.add(row);
            }

            Map<String, Object> summaryMap = new LinkedHashMap<>();
            summaryMap.put("totalRules", ruleRows.size());
            summaryMap.put("enabledRules", enabledCount);
            summaryMap.put("disabledRules", disabledCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("summary", summaryMap);
            result.put("rules", ruleRows);
            result.put("templates", describeTemplates());
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> createRule(
            Long tenantId,
            String displayName,
            String description,
            String templateKey,
            String conditionJson,
            String topicId,
            Boolean isEnabled) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String safeName = requireText(displayName, "事件规则名称不能为空");
        String safeTopicId = requireText(topicId, "必须绑定一个 ONS 通知主题 (topicId)");

        String resolvedCondition;
        if (StringUtils.isNotBlank(templateKey) && !"CUSTOM".equalsIgnoreCase(templateKey.trim())) {
            EventTemplate tpl = TEMPLATES.get(templateKey.trim().toUpperCase(Locale.ROOT));
            if (tpl == null) {
                throw new IllegalArgumentException("未知的事件模板: " + templateKey);
            }
            resolvedCondition = tpl.condition;
        } else {
            resolvedCondition = validateConditionJson(conditionJson);
        }

        ActionDetails onsAction = CreateNotificationServiceActionDetails.builder()
                .topicId(safeTopicId)
                .isEnabled(true)
                .description("Notify via ONS Topic")
                .build();

        TenantProxyBinder.applyForTenant(tenant);
        Events client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = eventsClientFactory.apply(provider);

            CreateRuleResponse resp = client.createRule(CreateRuleRequest.builder()
                    .createRuleDetails(CreateRuleDetails.builder()
                            .compartmentId(tenancyId)
                            .displayName(safeName)
                            .description(StringUtils.trimToNull(description))
                            .condition(resolvedCondition)
                            .isEnabled(isEnabled == null || isEnabled)
                            .actions(ActionDetailsList.builder()
                                    .actions(Collections.singletonList(onsAction))
                                    .build())
                            .build())
                    .build());
            Rule created = resp.getRule();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created.getId());
            out.put("displayName", created.getDisplayName());
            out.put("isEnabled", created.getIsEnabled());
            out.put("condition", created.getCondition());
            return out;
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> toggleRule(Long tenantId, String ruleId, Boolean isEnabled) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeRuleId = requireText(ruleId, "ruleId 不能为空");
        if (isEnabled == null) {
            throw new IllegalArgumentException("isEnabled 不能为空");
        }

        TenantProxyBinder.applyForTenant(tenant);
        Events client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = eventsClientFactory.apply(provider);

            UpdateRuleResponse resp = client.updateRule(UpdateRuleRequest.builder()
                    .ruleId(safeRuleId)
                    .updateRuleDetails(UpdateRuleDetails.builder().isEnabled(isEnabled).build())
                    .build());
            Rule updated = resp != null ? resp.getRule() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", updated != null ? updated.getId() : safeRuleId);
            out.put("isEnabled", updated != null ? updated.getIsEnabled() : isEnabled);
            return out;
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    public void deleteRule(Long tenantId, String ruleId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String safeRuleId = requireText(ruleId, "ruleId 不能为空");

        TenantProxyBinder.applyForTenant(tenant);
        Events client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = eventsClientFactory.apply(provider);
            client.deleteRule(DeleteRuleRequest.builder().ruleId(safeRuleId).build());
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    static String validateConditionJson(String raw) {
        String trimmed = requireText(raw, "事件匹配条件 (Condition JSON) 不能为空");
        if (trimmed.length() > 4000) {
            throw new IllegalArgumentException("匹配条件长度不能超过 4000 字符");
        }
        try {
            JSONObject obj = JSON.parseObject(trimmed);
            if (obj == null || !obj.containsKey("eventType")) {
                throw new IllegalArgumentException("匹配条件必须是包含 eventType 字段的合法 JSON 对象");
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("匹配条件不是合法 JSON: " + e.getMessage());
        }
    }

    private static List<Map<String, Object>> describeTemplates() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (EventTemplate tpl : TEMPLATES.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", tpl.key);
            m.put("labelZh", tpl.labelZh);
            m.put("labelEn", tpl.labelEn);
            m.put("descZh", tpl.descZh);
            m.put("descEn", tpl.descEn);
            m.put("condition", tpl.condition);
            list.add(m);
        }
        return list;
    }

    private List<RuleSummary> listAllRules(Events client, String tenancyId) {
        List<RuleSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListRulesResponse resp = client.listRules(ListRulesRequest.builder()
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

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI Events 客户端异常: {}", e.getMessage());
        }
    }

    private static String formatDate(Date date) {
        if (date == null) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }

    private static final class EventTemplate {
        private final String key;
        private final String labelZh;
        private final String labelEn;
        private final String descZh;
        private final String descEn;
        private final String condition;

        private EventTemplate(String key, String labelZh, String labelEn, String descZh, String descEn, String condition) {
            this.key = key;
            this.labelZh = labelZh;
            this.labelEn = labelEn;
            this.descZh = descZh;
            this.descEn = descEn;
            this.condition = condition;
        }
    }
}
