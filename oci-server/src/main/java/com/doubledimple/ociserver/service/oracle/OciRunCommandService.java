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
import com.oracle.bmc.computeinstanceagent.ComputeInstanceAgent;
import com.oracle.bmc.computeinstanceagent.ComputeInstanceAgentClient;
import com.oracle.bmc.computeinstanceagent.model.CreateInstanceAgentCommandDetails;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommand;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandContent;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecution;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecutionOutputContent;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecutionOutputViaTextDetails;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecutionSummary;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandOutputViaTextDetails;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandSourceViaTextDetails;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandTarget;
import com.oracle.bmc.computeinstanceagent.requests.CancelInstanceAgentCommandRequest;
import com.oracle.bmc.computeinstanceagent.requests.CreateInstanceAgentCommandRequest;
import com.oracle.bmc.computeinstanceagent.requests.GetInstanceAgentCommandExecutionRequest;
import com.oracle.bmc.computeinstanceagent.requests.ListInstanceAgentCommandExecutionsRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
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
 * OCI Run Command 云端免 SSH 远程命令执行服务（基于 Oracle Cloud Agent，完全免费）：
 * 支持在无需开放 22 端口、无需 SSH 密钥的前提下向实例下发 Shell 脚本、轮询实时执行结果、查看历史与取消任务。
 */
@Slf4j
@Service
public class OciRunCommandService {

    private static final int DEFAULT_TIMEOUT_SECONDS = 120;
    private static final int MIN_TIMEOUT_SECONDS = 10;
    private static final int MAX_TIMEOUT_SECONDS = 3600;
    private static final int MAX_SCRIPT_BYTES = 64 * 1024;

    private final OracleInstanceDetailRepository instanceRepository;
    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, ComputeInstanceAgent> agentClientFactory;

    @Autowired
    public OciRunCommandService(
            OracleInstanceDetailRepository instanceRepository,
            TenantRepository tenantRepository) {
        this(
                instanceRepository,
                tenantRepository,
                OciUtils::getProvider,
                provider -> ComputeInstanceAgentClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciRunCommandService(
            OracleInstanceDetailRepository instanceRepository,
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, ComputeInstanceAgent> agentClientFactory) {
        this.instanceRepository = instanceRepository;
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.agentClientFactory = agentClientFactory;
    }

    public Map<String, Object> listExecutions(String instanceKey, Integer limitParam) {
        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "BASIC_READ");
        final boolean canExecute = OciPermissions.allows(resolved.tenant, "INSTANCE_REINSTALL");
        final int limit = limitParam != null && limitParam > 0 ? Math.min(limitParam, 50) : 20;

        return TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            String compartmentId = StringUtils.isNotBlank(resolved.instance.getCompartmentId())
                    ? resolved.instance.getCompartmentId().trim()
                    : provider.getTenantId();
            return withAgent(provider, client -> {
                List<InstanceAgentCommandExecutionSummary> items = client.listInstanceAgentCommandExecutions(
                        ListInstanceAgentCommandExecutionsRequest.builder()
                                .compartmentId(compartmentId)
                                .instanceId(resolved.instance.getInstanceId())
                                .limit(limit)
                                .sortBy(ListInstanceAgentCommandExecutionsRequest.SortBy.Timecreated)
                                .sortOrder(ListInstanceAgentCommandExecutionsRequest.SortOrder.Desc)
                                .build()).getItems();

                List<Map<String, Object>> executions = new ArrayList<>();
                if (items != null) {
                    for (InstanceAgentCommandExecutionSummary item : items) {
                        executions.add(serializeExecutionSummary(item));
                    }
                }

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("instanceDbId", resolved.instance.getId());
                result.put("instanceId", safeStr(resolved.instance.getInstanceId()));
                result.put("instanceName", safeStr(resolved.instance.getDisplayName()));
                result.put("instanceState", safeStr(resolved.instance.getState()));
                result.put("canExecute", canExecute);
                result.put("executions", executions);
                return result;
            });
        });
    }

    public Map<String, Object> getExecution(String instanceKey, String commandId) {
        if (StringUtils.isBlank(commandId)) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "BASIC_READ");

        return TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            return withAgent(provider, client -> {
                InstanceAgentCommandExecution exec = client.getInstanceAgentCommandExecution(
                        GetInstanceAgentCommandExecutionRequest.builder()
                                .instanceAgentCommandId(commandId.trim())
                                .instanceId(resolved.instance.getInstanceId())
                                .build()).getInstanceAgentCommandExecution();
                return serializeExecution(exec);
            });
        });
    }

    public Map<String, Object> createCommand(
            String instanceKey,
            String displayName,
            String scriptText,
            Integer timeoutSeconds) {
        if (StringUtils.isBlank(scriptText)) {
            throw new IllegalArgumentException("脚本内容不能为空");
        }
        byte[] scriptBytes = scriptText.getBytes(StandardCharsets.UTF_8);
        if (scriptBytes.length > MAX_SCRIPT_BYTES) {
            throw new IllegalArgumentException("脚本内容超过 64 KB 上限");
        }
        int timeout = timeoutSeconds != null ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
        if (timeout < MIN_TIMEOUT_SECONDS || timeout > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("超时时间需在 " + MIN_TIMEOUT_SECONDS + " 至 " + MAX_TIMEOUT_SECONDS + " 秒之间");
        }

        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "INSTANCE_REINSTALL");

        return TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            String compartmentId = StringUtils.isNotBlank(resolved.instance.getCompartmentId())
                    ? resolved.instance.getCompartmentId().trim()
                    : provider.getTenantId();
            String safeName = StringUtils.isNotBlank(displayName)
                    ? displayName.trim()
                    : "cmd-" + System.currentTimeMillis();

            InstanceAgentCommandContent content = InstanceAgentCommandContent.builder()
                    .source(InstanceAgentCommandSourceViaTextDetails.builder()
                            .text(scriptText)
                            .build())
                    .output(InstanceAgentCommandOutputViaTextDetails.builder().build())
                    .build();

            CreateInstanceAgentCommandDetails details = CreateInstanceAgentCommandDetails.builder()
                    .compartmentId(compartmentId)
                    .displayName(safeName)
                    .executionTimeOutInSeconds(timeout)
                    .target(InstanceAgentCommandTarget.builder()
                            .instanceId(resolved.instance.getInstanceId())
                            .build())
                    .content(content)
                    .build();

            return withAgent(provider, client -> {
                InstanceAgentCommand created = client.createInstanceAgentCommand(
                        CreateInstanceAgentCommandRequest.builder()
                                .createInstanceAgentCommandDetails(details)
                                .build()).getInstanceAgentCommand();
                Map<String, Object> result = new LinkedHashMap<>();
                if (created != null) {
                    result.put("commandId", safeStr(created.getId()));
                    result.put("displayName", safeStr(created.getDisplayName()));
                    result.put("compartmentId", safeStr(created.getCompartmentId()));
                    result.put("executionTimeOutInSeconds", created.getExecutionTimeOutInSeconds());
                    result.put("timeCreated", formatDate(created.getTimeCreated()));
                }
                result.put("instanceId", safeStr(resolved.instance.getInstanceId()));
                return result;
            });
        });
    }

    public void cancelCommand(String instanceKey, String commandId) {
        if (StringUtils.isBlank(commandId)) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        ResolvedInstance resolved = resolveInstance(instanceKey);
        OciPermissions.require(resolved.tenant, "INSTANCE_REINSTALL");

        TenantProxyBinder.callWithTenant(resolved.tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(resolved.tenant);
            return withAgent(provider, client -> {
                client.cancelInstanceAgentCommand(CancelInstanceAgentCommandRequest.builder()
                        .instanceAgentCommandId(commandId.trim())
                        .build());
                return null;
            });
        });
    }

    private ResolvedInstance resolveInstance(String instanceKey) {
        if (StringUtils.isBlank(instanceKey)) {
            throw new IllegalArgumentException("instanceId 不能为空");
        }
        String key = instanceKey.trim();
        InstanceDetails instance;
        if (key.startsWith("ocid1.instance.")) {
            instance = instanceRepository.findByInstanceId(key);
        } else {
            long dbId;
            try {
                dbId = Long.parseLong(key);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("无效的实例 ID");
            }
            instance = instanceRepository.findById(dbId).orElse(null);
        }
        if (instance == null) {
            throw new IllegalArgumentException("未找到对应实例记录");
        }
        if (instance.getCloudType() != 1 || StringUtils.isBlank(instance.getInstanceId())) {
            throw new IllegalArgumentException("云端远程命令仅支持 OCI 计算实例");
        }
        Tenant tenant = tenantRepository.findById(instance.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("未找到该实例所属租户"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("云端远程命令仅支持 OCI 租户");
        }
        return new ResolvedInstance(instance, tenant);
    }

    private <T> T withAgent(SimpleAuthenticationDetailsProvider provider, Function<ComputeInstanceAgent, T> action) {
        try (ComputeInstanceAgent client = agentClientFactory.apply(provider)) {
            return action.apply(client);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    private Map<String, Object> serializeExecutionSummary(InstanceAgentCommandExecutionSummary s) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (s == null) return m;
        m.put("commandId", safeStr(s.getInstanceAgentCommandId()));
        m.put("instanceId", safeStr(s.getInstanceId()));
        m.put("displayName", safeStr(s.getDisplayName()));
        m.put("deliveryState", s.getDeliveryState() != null ? s.getDeliveryState().getValue() : "");
        m.put("lifecycleState", s.getLifecycleState() != null ? s.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(s.getTimeCreated()));
        m.put("timeUpdated", formatDate(s.getTimeUpdated()));
        appendOutputContent(m, s.getContent());
        return m;
    }

    private Map<String, Object> serializeExecution(InstanceAgentCommandExecution e) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (e == null) return m;
        m.put("commandId", safeStr(e.getInstanceAgentCommandId()));
        m.put("instanceId", safeStr(e.getInstanceId()));
        m.put("displayName", safeStr(e.getDisplayName()));
        m.put("deliveryState", e.getDeliveryState() != null ? e.getDeliveryState().getValue() : "");
        m.put("lifecycleState", e.getLifecycleState() != null ? e.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(e.getTimeCreated()));
        m.put("timeUpdated", formatDate(e.getTimeUpdated()));
        appendOutputContent(m, e.getContent());
        return m;
    }

    private void appendOutputContent(Map<String, Object> target, InstanceAgentCommandExecutionOutputContent content) {
        if (content == null) {
            target.put("exitCode", null);
            target.put("message", "");
            target.put("outputText", "");
            return;
        }
        target.put("exitCode", content.getExitCode());
        target.put("message", safeStr(content.getMessage()));
        if (content instanceof InstanceAgentCommandExecutionOutputViaTextDetails) {
            target.put("outputText", safeStr(((InstanceAgentCommandExecutionOutputViaTextDetails) content).getText()));
        } else {
            target.put("outputText", "");
        }
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String formatDate(Date date) {
        if (date == null) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date) + " UTC";
    }

    private static final class ResolvedInstance {
        private final InstanceDetails instance;
        private final Tenant tenant;

        private ResolvedInstance(InstanceDetails instance, Tenant tenant) {
            this.instance = instance;
            this.tenant = tenant;
        }
    }
}
