package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.responses.ListInstancesResponse;
import com.oracle.bmc.resourcescheduler.Schedule;
import com.oracle.bmc.resourcescheduler.model.CreateScheduleDetails;
import com.oracle.bmc.resourcescheduler.model.OperationStatus;
import com.oracle.bmc.resourcescheduler.model.Resource;
import com.oracle.bmc.resourcescheduler.model.ScheduleCollection;
import com.oracle.bmc.resourcescheduler.model.ScheduleSummary;
import com.oracle.bmc.resourcescheduler.requests.ActivateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.CreateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.DeactivateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.DeleteScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.ListSchedulesRequest;
import com.oracle.bmc.resourcescheduler.responses.ActivateScheduleResponse;
import com.oracle.bmc.resourcescheduler.responses.CreateScheduleResponse;
import com.oracle.bmc.resourcescheduler.responses.DeactivateScheduleResponse;
import com.oracle.bmc.resourcescheduler.responses.DeleteScheduleResponse;
import com.oracle.bmc.resourcescheduler.responses.ListSchedulesResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciResourceSchedulerServiceTest {

    private TenantRepository tenantRepository;
    private Schedule scheduleClient;
    private Compute computeClient;
    private OciResourceSchedulerService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        scheduleClient = mock(Schedule.class);
        computeClient = mock(Compute.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        Tenant tenant = new Tenant();
        tenant.setId(31L);
        tenant.setUserName("seoul-dev");
        tenant.setRegion("ap-seoul-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");

        when(tenantRepository.findById(31L)).thenReturn(Optional.of(tenant));
        service = new OciResourceSchedulerService(
                tenantRepository,
                t -> provider,
                p -> scheduleClient,
                p -> computeClient
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void getOverviewAggregatesSchedulesAndCandidateInstances() {
        ScheduleSummary s1 = ScheduleSummary.builder()
                .id("ocid1.resourceschedule.oc1..s1")
                .displayName("Nightly Stop")
                .action(ScheduleSummary.Action.StopResource)
                .recurrenceType(ScheduleSummary.RecurrenceType.Cron)
                .recurrenceDetails("0 0 * * *")
                .localTimeZone("Asia/Shanghai")
                .lifecycleState(com.oracle.bmc.resourcescheduler.model.Schedule.LifecycleState.Active)
                .lastRunStatus(OperationStatus.Succeeded)
                .resources(Collections.singletonList(Resource.builder().id("ocid1.instance.oc1..i1").build()))
                .timeNextRun(new Date())
                .build();
        ScheduleSummary sDeleted = ScheduleSummary.builder()
                .id("ocid1.resourceschedule.oc1..s2")
                .displayName("Removed")
                .lifecycleState(com.oracle.bmc.resourcescheduler.model.Schedule.LifecycleState.Deleted)
                .build();

        when(scheduleClient.listSchedules(any(ListSchedulesRequest.class))).thenReturn(
                ListSchedulesResponse.builder()
                        .scheduleCollection(ScheduleCollection.builder().items(Arrays.asList(s1, sDeleted)).build())
                        .build()
        );

        Instance running = Instance.builder()
                .id("ocid1.instance.oc1..i1")
                .displayName("arm-node-1")
                .shape("VM.Standard.A1.Flex")
                .lifecycleState(Instance.LifecycleState.Running)
                .build();
        Instance terminated = Instance.builder()
                .id("ocid1.instance.oc1..i2")
                .displayName("old-node")
                .lifecycleState(Instance.LifecycleState.Terminated)
                .build();
        when(computeClient.listInstances(any(ListInstancesRequest.class))).thenReturn(
                ListInstancesResponse.builder().items(Arrays.asList(running, terminated)).build()
        );

        Map<String, Object> overview = service.getOverview(31L);
        assertEquals(1, overview.get("totalCount"));
        assertEquals(1, overview.get("activeCount"));
        assertEquals(1, overview.get("stopActionCount"));

        List<Map<String, Object>> instances = (List<Map<String, Object>>) overview.get("candidateInstances");
        assertEquals(1, instances.size());
        assertEquals("arm-node-1", instances.get(0).get("displayName"));
    }

    @Test
    void createActivateDeactivateDeleteWorkAndValidateCron() {
        when(scheduleClient.createSchedule(any(CreateScheduleRequest.class))).thenReturn(
                CreateScheduleResponse.builder()
                        .opcWorkRequestId("ocid1.workrequest.oc1..wr1")
                        .schedule(com.oracle.bmc.resourcescheduler.model.Schedule.builder()
                                .id("ocid1.resourceschedule.oc1..s9")
                                .displayName("Morning Start")
                                .lifecycleState(com.oracle.bmc.resourcescheduler.model.Schedule.LifecycleState.Active)
                                .build())
                        .build()
        );

        Map<String, Object> created = service.createSchedule(
                31L, "Morning Start", "Start at 08:00",
                "START_RESOURCE", "CRON", "0 8 * * 1-5",
                Collections.singletonList("ocid1.instance.oc1..i1"), "Asia/Shanghai");
        assertEquals("ocid1.resourceschedule.oc1..s9", created.get("id"));
        assertEquals("START_RESOURCE", created.get("action"));

        ArgumentCaptor<CreateScheduleRequest> captor = ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(scheduleClient).createSchedule(captor.capture());
        assertEquals(CreateScheduleDetails.Action.StartResource,
                captor.getValue().getCreateScheduleDetails().getAction());
        assertEquals("Asia/Shanghai", captor.getValue().getCreateScheduleDetails().getLocalTimeZone());

        when(scheduleClient.activateSchedule(any(ActivateScheduleRequest.class)))
                .thenReturn(ActivateScheduleResponse.builder().build());
        when(scheduleClient.deactivateSchedule(any(DeactivateScheduleRequest.class)))
                .thenReturn(DeactivateScheduleResponse.builder().build());
        when(scheduleClient.deleteSchedule(any(DeleteScheduleRequest.class)))
                .thenReturn(DeleteScheduleResponse.builder().build());

        service.activateSchedule(31L, "ocid1.resourceschedule.oc1..s9");
        service.deactivateSchedule(31L, "ocid1.resourceschedule.oc1..s9");
        service.deleteSchedule(31L, "ocid1.resourceschedule.oc1..s9");

        verify(scheduleClient).activateSchedule(any(ActivateScheduleRequest.class));
        verify(scheduleClient).deactivateSchedule(any(DeactivateScheduleRequest.class));
        verify(scheduleClient).deleteSchedule(any(DeleteScheduleRequest.class));

        // 6-field cron rejected
        assertThrows(IllegalArgumentException.class, () ->
                service.createSchedule(31L, "Bad Cron", null, "STOP", "CRON", "0 0 0 * * *",
                        Collections.singletonList("ocid1.instance.oc1..i1"), "UTC"));
        // Invalid OCID rejected
        assertThrows(IllegalArgumentException.class, () ->
                service.createSchedule(31L, "Bad OCID", null, "STOP", "CRON", "0 0 * * *",
                        Collections.singletonList("not-an-ocid"), "UTC"));
    }
}
