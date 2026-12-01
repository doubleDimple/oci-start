package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.BootInstance;
import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.ocicommon.enums.BootTaskTypeEnum;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.InstanceShapeConfig;
import com.oracle.bmc.core.requests.GetInstanceRequest;
import com.oracle.bmc.core.requests.InstanceActionRequest;
import com.oracle.bmc.core.requests.UpdateInstanceRequest;
import com.oracle.bmc.core.responses.GetInstanceResponse;
import com.oracle.bmc.core.responses.InstanceActionResponse;
import com.oracle.bmc.core.responses.UpdateInstanceResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciInstancePollingExecutorTest {

    private static Tenant buildTenant() {
        Tenant tenant = new Tenant();
        tenant.setId(100L);
        tenant.setTenancy("ocid1.tenancy.oc1..test");
        tenant.setRegion("us-phoenix-1");
        tenant.setUserName("demo-account");
        return tenant;
    }

    private static InstanceDetails buildLocalInstance(String state, int ocpus, int mem) {
        InstanceDetails detail = new InstanceDetails();
        detail.setId(88L);
        detail.setTenantId(100L);
        detail.setInstanceId("ocid1.instance.oc1.phx.test1");
        detail.setDisplayName("arm-node-1");
        detail.setShape("VM.Standard.A1.Flex");
        detail.setState(state);
        detail.setOcpus(ocpus);
        detail.setMemoryInGBs(mem);
        return detail;
    }

    private static BootInstance buildTask(BootTaskTypeEnum type, int ocpu, int memory) {
        BootInstance task = new BootInstance();
        task.setId(500L);
        task.setBootId("boot-test-1");
        task.setTenantId(100L);
        task.setTaskType(type.getCode());
        task.setTargetInstanceDetailId(88L);
        task.setTargetInstanceId("ocid1.instance.oc1.phx.test1");
        task.setTargetInstanceName("arm-node-1");
        task.setOcpu(ocpu);
        task.setMemory(memory);
        task.setLoopTime(30);
        return task;
    }

    private static OciInstancePollingExecutor createExecutor(
            OracleInstanceDetailRepository repo,
            Compute compute) {
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);
        return new OciInstancePollingExecutor(repo, t -> provider, p -> compute);
    }

    @Test
    void resizeRetriesQuietlyOnOutOfHostCapacity() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("RUNNING", 2, 12);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance remote = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Running)
                .shapeConfig(InstanceShapeConfig.builder().ocpus(2f).memoryInGBs(12f).build())
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(remote).build());
        when(compute.updateInstance(any(UpdateInstanceRequest.class)))
                .thenThrow(new BmcException(500, "InternalError", "Out of host capacity.", "opc-1"));

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        OciInstancePollingExecutor.PollingAttemptResult res =
                executor.executeAttempt(buildTask(BootTaskTypeEnum.RESIZE, 4, 24), buildTenant());

        assertEquals(OciInstancePollingExecutor.AttemptStatus.RETRY_LATER, res.getStatus());
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void resizeSucceedsAndUpdatesLocalInstanceRecord() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("RUNNING", 2, 12);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance remote = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Running)
                .shapeConfig(InstanceShapeConfig.builder().ocpus(2f).memoryInGBs(12f).build())
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(remote).build());
        when(compute.updateInstance(any(UpdateInstanceRequest.class)))
                .thenReturn(UpdateInstanceResponse.builder().instance(remote).build());

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        OciInstancePollingExecutor.PollingAttemptResult res =
                executor.executeAttempt(buildTask(BootTaskTypeEnum.RESIZE, 4, 24), buildTenant());

        assertEquals(OciInstancePollingExecutor.AttemptStatus.SUCCEEDED, res.getStatus());
        ArgumentCaptor<UpdateInstanceRequest> captor = ArgumentCaptor.forClass(UpdateInstanceRequest.class);
        verify(compute).updateInstance(captor.capture());
        assertEquals(4.0f, captor.getValue().getUpdateInstanceDetails().getShapeConfig().getOcpus());
        assertEquals(24.0f, captor.getValue().getUpdateInstanceDetails().getShapeConfig().getMemoryInGBs());
        assertEquals(4, local.getOcpus());
        assertEquals(24, local.getMemoryInGBs());
        verify(repo).saveAndFlush(local);
    }

    @Test
    void resizeShortCircuitsWhenAlreadyAtTargetShape() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("RUNNING", 2, 12);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance remote = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Running)
                .shapeConfig(InstanceShapeConfig.builder().ocpus(4f).memoryInGBs(24f).build())
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(remote).build());

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        OciInstancePollingExecutor.PollingAttemptResult res =
                executor.executeAttempt(buildTask(BootTaskTypeEnum.RESIZE, 4, 24), buildTenant());

        assertEquals(OciInstancePollingExecutor.AttemptStatus.SUCCEEDED, res.getStatus());
        verify(compute, never()).updateInstance(any());
        assertEquals(4, local.getOcpus());
        assertEquals(24, local.getMemoryInGBs());
    }

    @Test
    void resizeFatalPausesOnLimitExceededOrTerminated() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("RUNNING", 2, 12);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance remote = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Running)
                .shapeConfig(InstanceShapeConfig.builder().ocpus(2f).memoryInGBs(12f).build())
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(remote).build());
        when(compute.updateInstance(any(UpdateInstanceRequest.class)))
                .thenThrow(new BmcException(400, "LimitExceeded", "The following service limits were exceeded", "opc-2"));

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        OciInstancePollingExecutor.PollingAttemptResult res =
                executor.executeAttempt(buildTask(BootTaskTypeEnum.RESIZE, 8, 48), buildTenant());

        assertEquals(OciInstancePollingExecutor.AttemptStatus.FATAL_PAUSE, res.getStatus());
    }

    @Test
    void startRetriesOnCapacityAndSucceedsWhenHostAvailable() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("STOPPED", 4, 24);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance stopped = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Stopped)
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(stopped).build());
        when(compute.instanceAction(any(InstanceActionRequest.class)))
                .thenThrow(new BmcException(429, "TooManyRequests", "Too many requests", "opc-3"))
                .thenReturn(InstanceActionResponse.builder().instance(stopped).build());

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        BootInstance task = buildTask(BootTaskTypeEnum.START, 4, 24);

        OciInstancePollingExecutor.PollingAttemptResult first = executor.executeAttempt(task, buildTenant());
        assertEquals(OciInstancePollingExecutor.AttemptStatus.RETRY_LATER, first.getStatus());

        OciInstancePollingExecutor.PollingAttemptResult second = executor.executeAttempt(task, buildTenant());
        assertEquals(OciInstancePollingExecutor.AttemptStatus.SUCCEEDED, second.getStatus());
        assertEquals("RUNNING", local.getState());
        verify(repo).saveAndFlush(local);
    }

    @Test
    void startShortCircuitsWhenAlreadyRunningAndFatalPausesWhenTerminated() {
        OracleInstanceDetailRepository repo = mock(OracleInstanceDetailRepository.class);
        Compute compute = mock(Compute.class);
        InstanceDetails local = buildLocalInstance("STOPPED", 4, 24);
        when(repo.findById(88L)).thenReturn(Optional.of(local));

        Instance running = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .lifecycleState(Instance.LifecycleState.Running)
                .build();
        Instance terminated = Instance.builder()
                .id("ocid1.instance.oc1.phx.test1")
                .displayName("arm-node-1")
                .lifecycleState(Instance.LifecycleState.Terminated)
                .build();
        when(compute.getInstance(any(GetInstanceRequest.class)))
                .thenReturn(GetInstanceResponse.builder().instance(running).build())
                .thenReturn(GetInstanceResponse.builder().instance(terminated).build());

        OciInstancePollingExecutor executor = createExecutor(repo, compute);
        BootInstance task = buildTask(BootTaskTypeEnum.START, 4, 24);

        OciInstancePollingExecutor.PollingAttemptResult runningRes = executor.executeAttempt(task, buildTenant());
        assertEquals(OciInstancePollingExecutor.AttemptStatus.SUCCEEDED, runningRes.getStatus());
        verify(compute, never()).instanceAction(any());

        OciInstancePollingExecutor.PollingAttemptResult termRes = executor.executeAttempt(task, buildTenant());
        assertEquals(OciInstancePollingExecutor.AttemptStatus.FATAL_PAUSE, termRes.getStatus());
    }
}
