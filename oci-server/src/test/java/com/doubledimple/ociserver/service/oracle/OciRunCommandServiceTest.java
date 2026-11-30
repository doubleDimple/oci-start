package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.computeinstanceagent.ComputeInstanceAgent;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommand;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecution;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecutionOutputViaTextDetails;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandExecutionSummary;
import com.oracle.bmc.computeinstanceagent.model.InstanceAgentCommandSourceViaTextDetails;
import com.oracle.bmc.computeinstanceagent.requests.CancelInstanceAgentCommandRequest;
import com.oracle.bmc.computeinstanceagent.requests.CreateInstanceAgentCommandRequest;
import com.oracle.bmc.computeinstanceagent.requests.GetInstanceAgentCommandExecutionRequest;
import com.oracle.bmc.computeinstanceagent.requests.ListInstanceAgentCommandExecutionsRequest;
import com.oracle.bmc.computeinstanceagent.responses.CreateInstanceAgentCommandResponse;
import com.oracle.bmc.computeinstanceagent.responses.GetInstanceAgentCommandExecutionResponse;
import com.oracle.bmc.computeinstanceagent.responses.ListInstanceAgentCommandExecutionsResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciRunCommandServiceTest {

    private OracleInstanceDetailRepository instanceRepository;
    private TenantRepository tenantRepository;
    private ComputeInstanceAgent agentClient;
    private SimpleAuthenticationDetailsProvider provider;
    private OciRunCommandService service;
    private Tenant tenant;
    private InstanceDetails instance;

    @BeforeEach
    void setUp() {
        instanceRepository = mock(OracleInstanceDetailRepository.class);
        tenantRepository = mock(TenantRepository.class);
        agentClient = mock(ComputeInstanceAgent.class);
        provider = mock(SimpleAuthenticationDetailsProvider.class);

        when(provider.getTenantId()).thenReturn("ocid1.tenancy.oc1..root");

        tenant = new Tenant();
        tenant.setId(7L);
        tenant.setCloudType(1);
        when(tenantRepository.findById(7L)).thenReturn(Optional.of(tenant));

        instance = new InstanceDetails();
        instance.setId(101L);
        instance.setTenantId(7L);
        instance.setCloudType(1);
        instance.setInstanceId("ocid1.instance.oc1..arm1");
        instance.setDisplayName("arm-worker-1");
        instance.setState("RUNNING");
        instance.setCompartmentId("ocid1.compartment.oc1..c1");
        when(instanceRepository.findById(101L)).thenReturn(Optional.of(instance));
        when(instanceRepository.findByInstanceId("ocid1.instance.oc1..arm1")).thenReturn(instance);

        service = new OciRunCommandService(
                instanceRepository,
                tenantRepository,
                t -> provider,
                p -> agentClient
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void listAndGetExecutionSerializeTextOutputAndExitCode() {
        InstanceAgentCommandExecutionOutputViaTextDetails output = InstanceAgentCommandExecutionOutputViaTextDetails.builder()
                .exitCode(0)
                .message("ok")
                .text("Filesystem Size Used Avail\n/dev/sda1 47G 8G 39G\n")
                .build();
        InstanceAgentCommandExecutionSummary summary = InstanceAgentCommandExecutionSummary.builder()
                .instanceAgentCommandId("ocid1.instanceagentcommand.oc1..cmd1")
                .instanceId("ocid1.instance.oc1..arm1")
                .displayName("disk-check")
                .deliveryState(InstanceAgentCommandExecutionSummary.DeliveryState.Visible)
                .lifecycleState(InstanceAgentCommandExecutionSummary.LifecycleState.Succeeded)
                .timeCreated(new Date())
                .timeUpdated(new Date())
                .content(output)
                .build();
        when(agentClient.listInstanceAgentCommandExecutions(any(ListInstanceAgentCommandExecutionsRequest.class)))
                .thenReturn(ListInstanceAgentCommandExecutionsResponse.builder()
                        .items(Collections.singletonList(summary))
                        .build());

        Map<String, Object> listResp = service.listExecutions("101", 10);
        List<Map<String, Object>> execs = (List<Map<String, Object>>) listResp.get("executions");
        assertEquals(1, execs.size());
        assertEquals("SUCCEEDED", execs.get(0).get("lifecycleState"));
        assertEquals(0, execs.get(0).get("exitCode"));
        assertTrue(String.valueOf(execs.get(0).get("outputText")).contains("/dev/sda1"));

        InstanceAgentCommandExecution detail = InstanceAgentCommandExecution.builder()
                .instanceAgentCommandId("ocid1.instanceagentcommand.oc1..cmd1")
                .instanceId("ocid1.instance.oc1..arm1")
                .displayName("disk-check")
                .deliveryState(InstanceAgentCommandExecution.DeliveryState.Visible)
                .lifecycleState(InstanceAgentCommandExecution.LifecycleState.Succeeded)
                .content(output)
                .build();
        when(agentClient.getInstanceAgentCommandExecution(any(GetInstanceAgentCommandExecutionRequest.class)))
                .thenReturn(GetInstanceAgentCommandExecutionResponse.builder()
                        .instanceAgentCommandExecution(detail)
                        .build());

        Map<String, Object> detailResp = service.getExecution("ocid1.instance.oc1..arm1", "ocid1.instanceagentcommand.oc1..cmd1");
        assertEquals(0, detailResp.get("exitCode"));
        assertEquals("disk-check", detailResp.get("displayName"));
    }

    @Test
    void createAndCancelEnforceValidationAndPermissions() {
        assertThrows(IllegalArgumentException.class, () -> service.createCommand("101", "empty", "   ", 60));
        assertThrows(IllegalArgumentException.class, () -> service.createCommand("101", "bad-timeout", "uptime", 5));

        InstanceAgentCommand created = InstanceAgentCommand.builder()
                .id("ocid1.instanceagentcommand.oc1..new1")
                .displayName("uptime-check")
                .compartmentId("ocid1.compartment.oc1..c1")
                .executionTimeOutInSeconds(60)
                .timeCreated(new Date())
                .build();
        when(agentClient.createInstanceAgentCommand(any(CreateInstanceAgentCommandRequest.class)))
                .thenReturn(CreateInstanceAgentCommandResponse.builder().instanceAgentCommand(created).build());

        Map<String, Object> resp = service.createCommand("101", "uptime-check", "uptime && free -h", 60);
        assertEquals("ocid1.instanceagentcommand.oc1..new1", resp.get("commandId"));

        ArgumentCaptor<CreateInstanceAgentCommandRequest> captor = ArgumentCaptor.forClass(CreateInstanceAgentCommandRequest.class);
        verify(agentClient).createInstanceAgentCommand(captor.capture());
        assertEquals("ocid1.instance.oc1..arm1", captor.getValue().getCreateInstanceAgentCommandDetails().getTarget().getInstanceId());
        InstanceAgentCommandSourceViaTextDetails src =
                (InstanceAgentCommandSourceViaTextDetails) captor.getValue().getCreateInstanceAgentCommandDetails().getContent().getSource();
        assertEquals("uptime && free -h", src.getText());

        service.cancelCommand("101", "ocid1.instanceagentcommand.oc1..new1");
        verify(agentClient).cancelInstanceAgentCommand(any(CancelInstanceAgentCommandRequest.class));

        tenant.setPermissionMode(OciPermissions.MODE);
        tenant.setPermissionsJson("[\"BASIC_READ\"]");
        assertThrows(OciPermissionDeniedException.class, () ->
                service.createCommand("101", "denied", "uptime", 60));
        assertThrows(OciPermissionDeniedException.class, () ->
                service.cancelCommand("101", "ocid1.instanceagentcommand.oc1..new1"));
    }
}
