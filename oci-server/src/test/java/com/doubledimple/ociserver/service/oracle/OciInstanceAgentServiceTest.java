package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.computeinstanceagent.Plugin;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentPluginSummary;
import com.oracle.bmc.computeinstanceagent.requests.ListInstanceAgentPluginsRequest;
import com.oracle.bmc.computeinstanceagent.responses.ListInstanceAgentPluginsResponse;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.InstanceAgentConfig;
import com.oracle.bmc.core.model.InstanceAgentPluginConfigDetails;
import com.oracle.bmc.core.model.UpdateInstanceAgentConfigDetails;
import com.oracle.bmc.core.requests.GetInstanceRequest;
import com.oracle.bmc.core.requests.UpdateInstanceRequest;
import com.oracle.bmc.core.responses.GetInstanceResponse;
import com.oracle.bmc.core.responses.UpdateInstanceResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciInstanceAgentServiceTest {

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId(21L);
        t.setTenancy("ocid1.tenancy.oc1..t21");
        t.setRegion("us-phoenix-1");
        return t;
    }

    private static InstanceDetails localInstance() {
        InstanceDetails d = new InstanceDetails();
        d.setId(513L);
        d.setTenantId(21L);
        d.setInstanceId("ocid1.instance.oc1.phx.inst513");
        d.setCompartmentId("ocid1.compartment.oc1..comp1");
        d.setDisplayName("arm-node-513");
        d.setState("RUNNING");
        return d;
    }

    @Test
    @SuppressWarnings("unchecked")
    void getAgentConfigMergesComputeConfigAndLivePluginStatus() {
        OracleInstanceDetailRepository instanceRepo = mock(OracleInstanceDetailRepository.class);
        TenantRepository tenantRepo = mock(TenantRepository.class);
        Compute compute = mock(Compute.class);
        Plugin plugin = mock(Plugin.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        when(instanceRepo.findById(513L)).thenReturn(Optional.of(localInstance()));
        when(tenantRepo.findById(21L)).thenReturn(Optional.of(tenant()));

        Instance remote = Instance.builder()
                .id("ocid1.instance.oc1.phx.inst513")
                .compartmentId("ocid1.compartment.oc1..comp1")
                .displayName("arm-node-513")
                .lifecycleState(Instance.LifecycleState.Running)
                .agentConfig(InstanceAgentConfig.builder()
                        .isMonitoringDisabled(false)
                        .isManagementDisabled(false)
                        .areAllPluginsDisabled(false)
                        .pluginsConfig(Arrays.asList(
                                InstanceAgentPluginConfigDetails.builder()
                                        .name(OciInstanceAgentService.PLUGIN_MONITORING)
                                        .desiredState(InstanceAgentPluginConfigDetails.DesiredState.Enabled)
                                        .build(),
                                InstanceAgentPluginConfigDetails.builder()
                                        .name("Bastion")
                                        .desiredState(InstanceAgentPluginConfigDetails.DesiredState.Disabled)
                                        .build()
                        ))
                        .build())
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(remote).build());
        when(plugin.listInstanceAgentPlugins(any(ListInstanceAgentPluginsRequest.class)))
                .thenReturn(ListInstanceAgentPluginsResponse.builder()
                        .items(Arrays.asList(
                                InstanceAgentPluginSummary.builder()
                                        .name(OciInstanceAgentService.PLUGIN_MONITORING)
                                        .status(InstanceAgentPluginSummary.Status.Running)
                                        .timeLastUpdatedUtc(new Date())
                                        .build(),
                                InstanceAgentPluginSummary.builder()
                                        .name(OciInstanceAgentService.PLUGIN_RUN_COMMAND)
                                        .status(InstanceAgentPluginSummary.Status.Running)
                                        .timeLastUpdatedUtc(new Date())
                                        .build()
                        ))
                        .build());

        OciInstanceAgentService service = new OciInstanceAgentService(
                instanceRepo, tenantRepo, t -> provider, p -> compute, p -> plugin);
        Map<String, Object> result = service.getAgentConfig("513");

        assertEquals(Boolean.TRUE, result.get("monitoringEnabled"));
        assertEquals("RUNNING", result.get("monitoringRuntimeStatus"));
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) result.get("plugins");
        assertEquals(3, plugins.size());
        assertEquals(OciInstanceAgentService.PLUGIN_MONITORING, plugins.get(0).get("name"));
        assertEquals("RUNNING", plugins.get(0).get("runtimeStatus"));
        assertEquals("Bastion", plugins.get(2).get("name"));
        assertEquals(Boolean.FALSE, plugins.get(2).get("enabled"));
    }

    @Test
    void updateMonitoringEnablesMonitoringAndPreservesOtherPlugins() {
        OracleInstanceDetailRepository instanceRepo = mock(OracleInstanceDetailRepository.class);
        TenantRepository tenantRepo = mock(TenantRepository.class);
        Compute compute = mock(Compute.class);
        Plugin plugin = mock(Plugin.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        when(instanceRepo.findById(513L)).thenReturn(Optional.of(localInstance()));
        when(tenantRepo.findById(21L)).thenReturn(Optional.of(tenant()));

        Instance before = Instance.builder()
                .id("ocid1.instance.oc1.phx.inst513")
                .compartmentId("ocid1.compartment.oc1..comp1")
                .displayName("arm-node-513")
                .lifecycleState(Instance.LifecycleState.Running)
                .agentConfig(InstanceAgentConfig.builder()
                        .isMonitoringDisabled(true)
                        .isManagementDisabled(false)
                        .areAllPluginsDisabled(true)
                        .pluginsConfig(Collections.singletonList(
                                InstanceAgentPluginConfigDetails.builder()
                                        .name(OciInstanceAgentService.PLUGIN_RUN_COMMAND)
                                        .desiredState(InstanceAgentPluginConfigDetails.DesiredState.Enabled)
                                        .build()
                        ))
                        .build())
                .build();
        Instance after = Instance.builder()
                .id("ocid1.instance.oc1.phx.inst513")
                .compartmentId("ocid1.compartment.oc1..comp1")
                .displayName("arm-node-513")
                .lifecycleState(Instance.LifecycleState.Running)
                .agentConfig(InstanceAgentConfig.builder()
                        .isMonitoringDisabled(false)
                        .isManagementDisabled(false)
                        .areAllPluginsDisabled(false)
                        .pluginsConfig(Arrays.asList(
                                InstanceAgentPluginConfigDetails.builder()
                                        .name(OciInstanceAgentService.PLUGIN_RUN_COMMAND)
                                        .desiredState(InstanceAgentPluginConfigDetails.DesiredState.Enabled)
                                        .build(),
                                InstanceAgentPluginConfigDetails.builder()
                                        .name(OciInstanceAgentService.PLUGIN_MONITORING)
                                        .desiredState(InstanceAgentPluginConfigDetails.DesiredState.Enabled)
                                        .build()
                        ))
                        .build())
                .build();

        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(before).build());
        when(compute.updateInstance(any(UpdateInstanceRequest.class)))
                .thenReturn(UpdateInstanceResponse.builder().instance(after).build());
        when(plugin.listInstanceAgentPlugins(any(ListInstanceAgentPluginsRequest.class)))
                .thenThrow(new RuntimeException("agent syncing"));

        OciInstanceAgentService service = new OciInstanceAgentService(
                instanceRepo, tenantRepo, t -> provider, p -> compute, p -> plugin);
        Map<String, Object> result = service.updateMonitoring("513", true);

        ArgumentCaptor<UpdateInstanceRequest> captor = ArgumentCaptor.forClass(UpdateInstanceRequest.class);
        verify(compute).updateInstance(captor.capture());
        UpdateInstanceAgentConfigDetails sent = captor.getValue().getUpdateInstanceDetails().getAgentConfig();
        assertNotNull(sent);
        assertFalse(sent.getIsMonitoringDisabled());
        assertFalse(sent.getAreAllPluginsDisabled());
        assertEquals(2, sent.getPluginsConfig().size());
        assertTrue(sent.getPluginsConfig().stream().anyMatch(p ->
                OciInstanceAgentService.PLUGIN_MONITORING.equals(p.getName())
                        && p.getDesiredState() == InstanceAgentPluginConfigDetails.DesiredState.Enabled));
        assertTrue(sent.getPluginsConfig().stream().anyMatch(p ->
                OciInstanceAgentService.PLUGIN_RUN_COMMAND.equals(p.getName())
                        && p.getDesiredState() == InstanceAgentPluginConfigDetails.DesiredState.Enabled));

        assertEquals(Boolean.TRUE, result.get("monitoringEnabled"));
        assertNotNull(result.get("warning"));
    }
}
