package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.responses.ListInstancesResponse;
import com.oracle.bmc.monitoring.Monitoring;
import com.oracle.bmc.monitoring.model.AggregatedDatapoint;
import com.oracle.bmc.monitoring.model.Alarm;
import com.oracle.bmc.monitoring.model.AlarmStatusSummary;
import com.oracle.bmc.monitoring.model.AlarmSummary;
import com.oracle.bmc.monitoring.model.MetricData;
import com.oracle.bmc.monitoring.requests.ListAlarmsRequest;
import com.oracle.bmc.monitoring.requests.ListAlarmsStatusRequest;
import com.oracle.bmc.monitoring.requests.SummarizeMetricsDataRequest;
import com.oracle.bmc.monitoring.requests.UpdateAlarmRequest;
import com.oracle.bmc.monitoring.responses.ListAlarmsResponse;
import com.oracle.bmc.monitoring.responses.ListAlarmsStatusResponse;
import com.oracle.bmc.monitoring.responses.SummarizeMetricsDataResponse;
import com.oracle.bmc.monitoring.responses.UpdateAlarmResponse;
import org.junit.jupiter.api.Test;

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
import static org.mockito.Mockito.when;

class OciMonitoringServiceTest {

    @Test
    void overviewMergesAlarmsWithLiveFiringStatus() {
        TenantRepository repo = mock(TenantRepository.class);
        Monitoring monClient = mock(Monitoring.class);
        Compute computeClient = mock(Compute.class);
        Tenant tenant = sampleTenant(30L);
        when(repo.findById(30L)).thenReturn(Optional.of(tenant));

        AlarmSummary firingAlarm = AlarmSummary.builder()
                .id("alarm-1")
                .displayName("High CPU")
                .namespace("oci_computeagent")
                .query("CpuUtilization[5m].mean() > 85")
                .severity(AlarmSummary.Severity.Critical)
                .isEnabled(true)
                .lifecycleState(Alarm.LifecycleState.Active)
                .build();
        AlarmSummary okAlarm = AlarmSummary.builder()
                .id("alarm-2")
                .displayName("High Memory")
                .namespace("oci_computeagent")
                .query("MemoryUtilization[5m].mean() > 90")
                .severity(AlarmSummary.Severity.Warning)
                .isEnabled(true)
                .lifecycleState(Alarm.LifecycleState.Active)
                .build();

        when(monClient.listAlarms(any(ListAlarmsRequest.class)))
                .thenReturn(ListAlarmsResponse.builder().items(Arrays.asList(firingAlarm, okAlarm)).build());
        when(monClient.listAlarmsStatus(any(ListAlarmsStatusRequest.class)))
                .thenReturn(ListAlarmsStatusResponse.builder().items(Arrays.asList(
                        AlarmStatusSummary.builder().id("alarm-1").status(AlarmStatusSummary.Status.Firing).timestampTriggered(new Date()).build(),
                        AlarmStatusSummary.builder().id("alarm-2").status(AlarmStatusSummary.Status.Ok).build()
                )).build());
        when(computeClient.listInstances(any(ListInstancesRequest.class)))
                .thenReturn(ListInstancesResponse.builder().items(Collections.emptyList()).build());

        OciMonitoringService service = new OciMonitoringService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> monClient, p -> computeClient);

        Map<String, Object> overview = service.getOverview(30L);
        assertEquals("ocid1.tenancy.oc1..example", overview.get("tenancyId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(2, summary.get("totalAlarms"));
        assertEquals(1, summary.get("firingCount"));
        assertEquals(1, summary.get("okCount"));
    }

    @Test
    void queryMetricsBuildsSafeMqlAndComputesStats() {
        TenantRepository repo = mock(TenantRepository.class);
        Monitoring monClient = mock(Monitoring.class);
        Compute computeClient = mock(Compute.class);
        Tenant tenant = sampleTenant(31L);
        when(repo.findById(31L)).thenReturn(Optional.of(tenant));

        long now = System.currentTimeMillis();
        MetricData md = MetricData.builder()
                .name("CpuUtilization")
                .namespace("oci_computeagent")
                .dimensions(Collections.singletonMap("resourceDisplayName", "arm-node-1"))
                .metadata(Collections.singletonMap("unit", "percent"))
                .aggregatedDatapoints(Arrays.asList(
                        AggregatedDatapoint.builder().timestamp(new Date(now - 300_000L)).value(20.0).build(),
                        AggregatedDatapoint.builder().timestamp(new Date(now)).value(40.0).build()
                ))
                .build();
        when(monClient.summarizeMetricsData(any(SummarizeMetricsDataRequest.class)))
                .thenReturn(SummarizeMetricsDataResponse.builder().items(Collections.singletonList(md)).build());

        OciMonitoringService service = new OciMonitoringService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> monClient, p -> computeClient);

        Map<String, Object> result = service.queryMetrics(
                31L, "oci_computeagent", "CpuUtilization", "mean", "5m", "ocid1.instance.oc1..abc", 6, null);
        assertEquals("CpuUtilization[5m]{resourceId = \"ocid1.instance.oc1..abc\"}.mean()", result.get("query"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) result.get("series");
        assertEquals(1, series.size());
        assertEquals("arm-node-1", series.get(0).get("label"));
        assertEquals(40.0, series.get(0).get("latest"));
        assertEquals(30.0, series.get(0).get("avg"));
        assertEquals(40.0, series.get(0).get("max"));

        // Invalid statistic rejected
        assertThrows(IllegalArgumentException.class,
                () -> service.queryMetrics(31L, "oci_computeagent", "CpuUtilization", "evil()", "5m", null, 6, null));

        // Toggle alarm works
        when(monClient.updateAlarm(any(UpdateAlarmRequest.class)))
                .thenReturn(UpdateAlarmResponse.builder()
                        .alarm(Alarm.builder().id("alarm-1").isEnabled(false).build())
                        .build());
        Map<String, Object> toggled = service.toggleAlarm(31L, "alarm-1", false);
        assertEquals(Boolean.FALSE, toggled.get("isEnabled"));
    }

    @Test
    void overviewAndMetricsDiscoverSubCompartmentInstancesAndFallbackToSubCompartmentMetrics() {
        TenantRepository repo = mock(TenantRepository.class);
        OracleInstanceDetailRepository instanceRepo = mock(OracleInstanceDetailRepository.class);
        Monitoring monClient = mock(Monitoring.class);
        Compute computeClient = mock(Compute.class);
        Tenant tenant = sampleTenant(32L);
        when(repo.findById(32L)).thenReturn(Optional.of(tenant));

        String rootId = "ocid1.tenancy.oc1..example";
        String subId = "ocid1.compartment.oc1..sub1";

        when(monClient.listAlarms(any(ListAlarmsRequest.class)))
                .thenReturn(ListAlarmsResponse.builder().items(Collections.emptyList()).build());
        when(monClient.listAlarmsStatus(any(ListAlarmsStatusRequest.class)))
                .thenReturn(ListAlarmsStatusResponse.builder().items(Collections.emptyList()).build());

        Instance subInst = Instance.builder()
                .id("ocid1.instance.oc1..subinst1")
                .displayName("sj-arm-prod")
                .shape("VM.Standard.A1.Flex")
                .compartmentId(subId)
                .lifecycleState(Instance.LifecycleState.Running)
                .build();
        when(computeClient.listInstances(any(ListInstancesRequest.class))).thenAnswer(inv -> {
            ListInstancesRequest req = inv.getArgument(0);
            if (subId.equals(req.getCompartmentId())) {
                return ListInstancesResponse.builder().items(Collections.singletonList(subInst)).build();
            }
            return ListInstancesResponse.builder().items(Collections.emptyList()).build();
        });

        long now = System.currentTimeMillis();
        MetricData subMetric = MetricData.builder()
                .name("CpuUtilization")
                .namespace("oci_computeagent")
                .dimensions(Collections.singletonMap("resourceDisplayName", "sj-arm-prod"))
                .metadata(Collections.singletonMap("unit", "percent"))
                .aggregatedDatapoints(Collections.singletonList(
                        AggregatedDatapoint.builder().timestamp(new Date(now)).value(12.5).build()))
                .build();
        when(monClient.summarizeMetricsData(any(SummarizeMetricsDataRequest.class))).thenAnswer(inv -> {
            SummarizeMetricsDataRequest req = inv.getArgument(0);
            if (subId.equals(req.getCompartmentId())) {
                return SummarizeMetricsDataResponse.builder().items(Collections.singletonList(subMetric)).build();
            }
            return SummarizeMetricsDataResponse.builder().items(Collections.emptyList()).build();
        });

        InstanceDetails local = new InstanceDetails();
        local.setInstanceId("ocid1.instance.oc1..subinst1");
        local.setDisplayName("sj-arm-prod");
        local.setCompartmentId(subId);
        local.setVnicIds("ocid1.vnic.oc1..v1");
        when(instanceRepo.findByTenantId(32L)).thenReturn(Collections.singletonList(local));
        when(instanceRepo.findByInstanceId("ocid1.instance.oc1..subinst1")).thenReturn(local);

        OciMonitoringService service = new OciMonitoringService(
                repo,
                instanceRepo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> monClient,
                p -> computeClient,
                (t, r) -> Arrays.asList(rootId, subId));

        Map<String, Object> overview = service.getOverview(32L);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("instanceCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> instances = (List<Map<String, Object>>) overview.get("instances");
        assertEquals(subId, instances.get(0).get("compartmentId"));

        // Tenant-wide query falls back from empty root+subtree to sub-compartment
        Map<String, Object> metrics = service.queryMetrics(
                32L, "oci_computeagent", "CpuUtilization", "mean", "5m", null, 6, null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) metrics.get("series");
        assertEquals(1, series.size());
        assertEquals("sj-arm-prod", series.get(0).get("label"));
        assertEquals(12.5, series.get(0).get("latest"));

        // oci_vcn per-instance query resolves VNIC OCID automatically
        Map<String, Object> vcnMetrics = service.queryMetrics(
                32L, "oci_vcn", "VnicToNetworkBytes", "sum", "5m", "ocid1.instance.oc1..subinst1", 6, null, subId);
        assertEquals("VnicToNetworkBytes[5m]{resourceId = \"ocid1.vnic.oc1..v1\"}.sum()", vcnMetrics.get("query"));
    }

    private static Tenant sampleTenant(Long id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenancy("ocid1.tenancy.oc1..example");
        tenant.setTenantId("ocid1.user.oc1..example");
        tenant.setRegion("us-sanjose-1");
        return tenant;
    }
}
