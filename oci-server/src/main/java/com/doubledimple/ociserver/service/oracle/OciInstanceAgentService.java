package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.computeinstanceagent.Plugin;
import com.oracle.bmc.computeinstanceagent.PluginClient;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentPluginSummary;
import com.oracle.bmc.computeinstanceagent.requests.ListInstanceAgentPluginsRequest;
import com.oracle.bmc.computeinstanceagent.responses.ListInstanceAgentPluginsResponse;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.InstanceAgentConfig;
import com.oracle.bmc.core.model.InstanceAgentPluginConfigDetails;
import com.oracle.bmc.core.model.UpdateInstanceAgentConfigDetails;
import com.oracle.bmc.core.model.UpdateInstanceDetails;
import com.oracle.bmc.core.requests.GetInstanceRequest;
import com.oracle.bmc.core.requests.UpdateInstanceRequest;
import com.oracle.bmc.core.responses.GetInstanceResponse;
import com.oracle.bmc.core.responses.UpdateInstanceResponse;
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
 * 实例云端监控与 Cloud Agent 插件配置管理服务：
 * - 通过 Compute API (GetInstance / UpdateInstance) 读取和开关实例级监控 (isMonitoringDisabled / Compute Instance Monitoring) 及插件配置
 * - 通过 ComputeInstanceAgent Plugin API 实时拉取各代理插件运行状态 (RUNNING / STOPPED / NOT_SUPPORTED)
 */
@Slf4j
@Service
public class OciInstanceAgentService {

    public static final String PLUGIN_MONITORING = "Compute Instance Monitoring";
    public static final String PLUGIN_RUN_COMMAND = "Compute Instance Run Command";

    private final OracleInstanceDetailRepository instanceRepository;
    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Plugin> pluginFactory;

    @Autowired
    public OciInstanceAgentService(
            OracleInstanceDetailRepository instanceRepository,
            TenantRepository tenantRepository) {
        this(
                instanceRepository,
                tenantRepository,
                OciUtils::getProvider,
                provider -> ComputeClient.builder().clientConfigurator(ProxyContext.get()).build(provider),
                provider -> PluginClient.builder().clientConfigurator(ProxyContext.get()).build(provider)
        );
    }

    OciInstanceAgentService(
            OracleInstanceDetailRepository instanceRepository,
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeFactory,
            Function<SimpleAuthenticationDetailsProvider, Plugin> pluginFactory) {
        this.instanceRepository = instanceRepository;
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.computeFactory = computeFactory;
        this.pluginFactory = pluginFactory;
    }

    public Map<String, Object> getAgentConfig(String instanceKey) {
        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "BASIC_READ");
        boolean canManage = OciPermissions.allows(resolved.tenant, "INSTANCE_UPDATE");

        return TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            Compute compute = null;
            Plugin pluginClient = null;
            try {
                compute = computeFactory.apply(provider);
                GetInstanceResponse resp = compute.getInstance(
                        GetInstanceRequest.builder().instanceId(resolved.instanceOcid).build());
                Instance remote = resp != null ? resp.getInstance() : null;
                if (remote == null) {
                    throw new IllegalStateException("未查询到云端实例信息");
                }
                String compartmentId = resolveCompartmentId(remote, resolved.instance, provider);
                List<InstanceAgentPluginSummary> livePlugins = Collections.emptyList();
                String livePluginsWarning = null;
                try {
                    pluginClient = pluginFactory.apply(provider);
                    ListInstanceAgentPluginsResponse pluginResp = pluginClient.listInstanceAgentPlugins(
                            ListInstanceAgentPluginsRequest.builder()
                                    .compartmentId(compartmentId)
                                    .instanceagentId(resolved.instanceOcid)
                                    .build());
                    if (pluginResp != null && pluginResp.getItems() != null) {
                        livePlugins = pluginResp.getItems();
                    }
                } catch (Exception e) {
                    log.debug("拉取实例 Agent 插件实时状态降级 instanceId={}: {}", resolved.instanceOcid, e.getMessage());
                    livePluginsWarning = "未能获取代理插件实时运行态（实例可能处于停机、刚创建或未安装云代理），当前展示云端配置状态。";
                }
                return buildResponse(resolved, remote, livePlugins, livePluginsWarning, canManage);
            } finally {
                closeQuietly(pluginClient);
                closeQuietly(compute);
            }
        });
    }

    public Map<String, Object> updateMonitoring(String instanceKey, boolean enabled) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("monitoringEnabled", enabled);
        return updateAgentConfig(instanceKey, body);
    }

    public Map<String, Object> updateAgentConfig(String instanceKey, Map<String, Object> request) {
        if (request == null || request.isEmpty()) {
            throw new IllegalArgumentException("配置参数不能为空");
        }
        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "INSTANCE_UPDATE");

        Boolean monitoringEnabled = readBoolean(request.get("monitoringEnabled"));
        Boolean managementEnabled = readBoolean(request.get("managementEnabled"));
        Boolean allPluginsDisabled = readBoolean(request.get("allPluginsDisabled"));
        String pluginName = request.get("pluginName") != null ? String.valueOf(request.get("pluginName")).trim() : "";
        Boolean pluginEnabled = readBoolean(request.get("pluginEnabled"));

        if (monitoringEnabled == null && managementEnabled == null && allPluginsDisabled == null
                && (StringUtils.isBlank(pluginName) || pluginEnabled == null)) {
            throw new IllegalArgumentException("请至少指定一项监控或插件开关变更");
        }

        return TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            Compute compute = null;
            Plugin pluginClient = null;
            try {
                compute = computeFactory.apply(provider);
                GetInstanceResponse currentResp = compute.getInstance(
                        GetInstanceRequest.builder().instanceId(resolved.instanceOcid).build());
                Instance current = currentResp != null ? currentResp.getInstance() : null;
                if (current == null) {
                    throw new IllegalStateException("未查询到云端实例信息");
                }
                Instance.LifecycleState state = current.getLifecycleState();
                if (state == Instance.LifecycleState.Terminated || state == Instance.LifecycleState.Terminating) {
                    throw new IllegalStateException("已终止的实例无法修改监控与代理配置");
                }

                InstanceAgentConfig existing = current.getAgentConfig();
                boolean nextMonitoringDisabled = existing != null && Boolean.TRUE.equals(existing.getIsMonitoringDisabled());
                boolean nextManagementDisabled = existing != null && Boolean.TRUE.equals(existing.getIsManagementDisabled());
                boolean nextAllPluginsDisabled = existing != null && Boolean.TRUE.equals(existing.getAreAllPluginsDisabled());

                LinkedHashMap<String, InstanceAgentPluginConfigDetails.DesiredState> pluginDesiredMap = new LinkedHashMap<>();
                if (existing != null && existing.getPluginsConfig() != null) {
                    for (InstanceAgentPluginConfigDetails cfg : existing.getPluginsConfig()) {
                        if (cfg != null && StringUtils.isNotBlank(cfg.getName()) && cfg.getDesiredState() != null) {
                            pluginDesiredMap.put(cfg.getName().trim(), cfg.getDesiredState());
                        }
                    }
                }

                if (allPluginsDisabled != null) {
                    nextAllPluginsDisabled = allPluginsDisabled;
                    if (allPluginsDisabled) {
                        nextMonitoringDisabled = true;
                        nextManagementDisabled = true;
                    }
                }

                if (monitoringEnabled != null) {
                    nextMonitoringDisabled = !monitoringEnabled;
                    if (monitoringEnabled) {
                        nextAllPluginsDisabled = false;
                    }
                    pluginDesiredMap.put(
                            PLUGIN_MONITORING,
                            monitoringEnabled
                                    ? InstanceAgentPluginConfigDetails.DesiredState.Enabled
                                    : InstanceAgentPluginConfigDetails.DesiredState.Disabled
                    );
                }

                if (managementEnabled != null) {
                    nextManagementDisabled = !managementEnabled;
                    if (managementEnabled) {
                        nextAllPluginsDisabled = false;
                    }
                }

                if (StringUtils.isNotBlank(pluginName) && pluginEnabled != null) {
                    if (pluginEnabled) {
                        nextAllPluginsDisabled = false;
                    }
                    pluginDesiredMap.put(
                            pluginName,
                            pluginEnabled
                                    ? InstanceAgentPluginConfigDetails.DesiredState.Enabled
                                    : InstanceAgentPluginConfigDetails.DesiredState.Disabled
                    );
                    if (PLUGIN_MONITORING.equalsIgnoreCase(pluginName)) {
                        nextMonitoringDisabled = !pluginEnabled;
                    }
                }

                List<InstanceAgentPluginConfigDetails> nextPlugins = new ArrayList<>();
                for (Map.Entry<String, InstanceAgentPluginConfigDetails.DesiredState> entry : pluginDesiredMap.entrySet()) {
                    nextPlugins.add(InstanceAgentPluginConfigDetails.builder()
                            .name(entry.getKey())
                            .desiredState(entry.getValue())
                            .build());
                }

                UpdateInstanceAgentConfigDetails.Builder agentBuilder = UpdateInstanceAgentConfigDetails.builder()
                        .isMonitoringDisabled(nextMonitoringDisabled)
                        .isManagementDisabled(nextManagementDisabled)
                        .areAllPluginsDisabled(nextAllPluginsDisabled);
                if (!nextPlugins.isEmpty()) {
                    agentBuilder.pluginsConfig(nextPlugins);
                }

                UpdateInstanceResponse updatedResp = compute.updateInstance(
                        UpdateInstanceRequest.builder()
                                .instanceId(resolved.instanceOcid)
                                .updateInstanceDetails(UpdateInstanceDetails.builder()
                                        .agentConfig(agentBuilder.build())
                                        .build())
                                .build());
                Instance updated = updatedResp != null && updatedResp.getInstance() != null
                        ? updatedResp.getInstance()
                        : current;

                String compartmentId = resolveCompartmentId(updated, resolved.instance, provider);
                List<InstanceAgentPluginSummary> livePlugins = Collections.emptyList();
                String livePluginsWarning = null;
                try {
                    pluginClient = pluginFactory.apply(provider);
                    ListInstanceAgentPluginsResponse pluginResp = pluginClient.listInstanceAgentPlugins(
                            ListInstanceAgentPluginsRequest.builder()
                                    .compartmentId(compartmentId)
                                    .instanceagentId(resolved.instanceOcid)
                                    .build());
                    if (pluginResp != null && pluginResp.getItems() != null) {
                        livePlugins = pluginResp.getItems();
                    }
                } catch (Exception e) {
                    log.debug("更新后拉取插件运行态降级 instanceId={}: {}", resolved.instanceOcid, e.getMessage());
                    livePluginsWarning = "配置已提交至云端，插件运行态同步通常需要 1–2 分钟。";
                }

                log.info("实例监控/代理配置已更新 instanceId={}, monitoringDisabled={}, managementDisabled={}, allPluginsDisabled={}",
                        resolved.instanceOcid, nextMonitoringDisabled, nextManagementDisabled, nextAllPluginsDisabled);
                return buildResponse(resolved, updated, livePlugins, livePluginsWarning, true);
            } finally {
                closeQuietly(pluginClient);
                closeQuietly(compute);
            }
        });
    }

    private Map<String, Object> buildResponse(
            ResolvedInstance resolved,
            Instance remote,
            List<InstanceAgentPluginSummary> livePlugins,
            String livePluginsWarning,
            boolean canManage) {
        InstanceAgentConfig cfg = remote.getAgentConfig();
        boolean isMonitoringDisabled = cfg != null && Boolean.TRUE.equals(cfg.getIsMonitoringDisabled());
        boolean isManagementDisabled = cfg != null && Boolean.TRUE.equals(cfg.getIsManagementDisabled());
        boolean areAllPluginsDisabled = cfg != null && Boolean.TRUE.equals(cfg.getAreAllPluginsDisabled());

        Map<String, InstanceAgentPluginConfigDetails.DesiredState> desiredByName = new LinkedHashMap<>();
        if (cfg != null && cfg.getPluginsConfig() != null) {
            for (InstanceAgentPluginConfigDetails item : cfg.getPluginsConfig()) {
                if (item != null && StringUtils.isNotBlank(item.getName()) && item.getDesiredState() != null) {
                    desiredByName.put(item.getName().trim(), item.getDesiredState());
                }
            }
        }

        Map<String, InstanceAgentPluginSummary> liveByName = new LinkedHashMap<>();
        if (livePlugins != null) {
            for (InstanceAgentPluginSummary item : livePlugins) {
                if (item != null && StringUtils.isNotBlank(item.getName())) {
                    liveByName.put(item.getName().trim(), item);
                }
            }
        }

        // 保证核心插件（监控 + 远程命令）始终排在前面
        List<String> orderedNames = new ArrayList<>();
        orderedNames.add(PLUGIN_MONITORING);
        orderedNames.add(PLUGIN_RUN_COMMAND);
        for (String name : desiredByName.keySet()) {
            if (!orderedNames.contains(name)) {
                orderedNames.add(name);
            }
        }
        for (String name : liveByName.keySet()) {
            if (!orderedNames.contains(name)) {
                orderedNames.add(name);
            }
        }

        List<Map<String, Object>> pluginItems = new ArrayList<>();
        String monitoringRuntimeStatus = "UNKNOWN";
        for (String name : orderedNames) {
            InstanceAgentPluginConfigDetails.DesiredState desired = desiredByName.get(name);
            InstanceAgentPluginSummary live = liveByName.get(name);
            String desiredStr;
            if (areAllPluginsDisabled) {
                desiredStr = "DISABLED";
            } else if (desired != null) {
                desiredStr = desired.getValue();
            } else if (PLUGIN_MONITORING.equals(name)) {
                desiredStr = isMonitoringDisabled ? "DISABLED" : "ENABLED";
            } else if (PLUGIN_RUN_COMMAND.equals(name)) {
                desiredStr = isManagementDisabled ? "DISABLED" : "ENABLED";
            } else if (live != null && live.getStatus() == InstanceAgentPluginSummary.Status.Running) {
                desiredStr = "ENABLED";
            } else {
                desiredStr = "DISABLED";
            }

            String runtimeStatus = live != null && live.getStatus() != null
                    ? live.getStatus().getValue()
                    : "UNKNOWN";
            if (PLUGIN_MONITORING.equals(name)) {
                monitoringRuntimeStatus = runtimeStatus;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("desiredState", desiredStr);
            item.put("enabled", "ENABLED".equalsIgnoreCase(desiredStr));
            item.put("runtimeStatus", runtimeStatus);
            item.put("timeLastUpdated", live != null ? formatDate(live.getTimeLastUpdatedUtc()) : "");
            pluginItems.add(item);
        }

        InstanceAgentPluginConfigDetails.DesiredState monitorDesired = desiredByName.get(PLUGIN_MONITORING);
        boolean monitoringEnabled = !areAllPluginsDisabled
                && !isMonitoringDisabled
                && (monitorDesired == null || monitorDesired == InstanceAgentPluginConfigDetails.DesiredState.Enabled);
        boolean managementEnabled = !areAllPluginsDisabled && !isManagementDisabled;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instanceId", resolved.instance.getId() != null ? String.valueOf(resolved.instance.getId()) : "");
        result.put("instanceOcid", resolved.instanceOcid);
        result.put("instanceName", StringUtils.defaultIfBlank(remote.getDisplayName(), resolved.instance.getDisplayName()));
        result.put("instanceState", remote.getLifecycleState() != null ? remote.getLifecycleState().getValue() : resolved.instance.getState());
        result.put("monitoringEnabled", monitoringEnabled);
        result.put("monitoringRuntimeStatus", monitoringRuntimeStatus);
        result.put("managementEnabled", managementEnabled);
        result.put("allPluginsDisabled", areAllPluginsDisabled);
        result.put("canManage", canManage);
        result.put("plugins", pluginItems);
        result.put("warning", livePluginsWarning);
        return result;
    }

    private ResolvedInstance resolveInstance(String instanceKey) {
        if (StringUtils.isBlank(instanceKey)) {
            throw new IllegalArgumentException("实例 ID 不能为空");
        }
        String trimmed = instanceKey.trim();
        InstanceDetails instance = trimmed.startsWith("ocid1.instance.")
                ? instanceRepository.findByInstanceId(trimmed)
                : instanceRepository.findById(parseLongId(trimmed)).orElse(null);
        if (instance == null) {
            throw new IllegalArgumentException("目标实例不存在");
        }
        if (StringUtils.isBlank(instance.getInstanceId())) {
            throw new IllegalArgumentException("目标实例缺少云端 OCID，请先同步实例信息");
        }
        Tenant tenant = tenantRepository.findById(instance.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("实例所属租户不存在"));
        return new ResolvedInstance(instance, tenant, instance.getInstanceId().trim());
    }

    private static Long parseLongId(String raw) {
        try {
            return Long.valueOf(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("无效的实例 ID");
        }
    }

    private static Boolean readBoolean(Object value) {
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        String text = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(text) || "1".equals(text)) return Boolean.TRUE;
        if ("false".equals(text) || "0".equals(text)) return Boolean.FALSE;
        return null;
    }

    private static String resolveCompartmentId(Instance remote, InstanceDetails local, SimpleAuthenticationDetailsProvider provider) {
        if (remote != null && StringUtils.isNotBlank(remote.getCompartmentId())) {
            return remote.getCompartmentId().trim();
        }
        if (local != null && StringUtils.isNotBlank(local.getCompartmentId())) {
            return local.getCompartmentId().trim();
        }
        return provider.getTenantId();
    }

    private static String formatDate(Date date) {
        if (date == null) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date) + " UTC";
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private static final class ResolvedInstance {
        private final InstanceDetails instance;
        private final Tenant tenant;
        private final String instanceOcid;

        private ResolvedInstance(InstanceDetails instance, Tenant tenant, String instanceOcid) {
            this.instance = instance;
            this.tenant = tenant;
            this.instanceOcid = instanceOcid;
        }
    }
}
