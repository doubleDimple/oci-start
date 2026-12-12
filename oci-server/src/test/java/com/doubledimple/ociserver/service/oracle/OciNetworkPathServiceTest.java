package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.vnmonitoring.VnMonitoring;
import com.oracle.bmc.vnmonitoring.model.AllowedSecurityAction;
import com.oracle.bmc.vnmonitoring.model.DeniedSecurityAction;
import com.oracle.bmc.vnmonitoring.model.DeniedSecurityActionDetails;
import com.oracle.bmc.vnmonitoring.model.ForwardedRoutingAction;
import com.oracle.bmc.vnmonitoring.model.IpAddressEndpoint;
import com.oracle.bmc.vnmonitoring.model.NoRouteRoutingAction;
import com.oracle.bmc.vnmonitoring.model.NoRouteRoutingActionDetails;
import com.oracle.bmc.vnmonitoring.model.OperationStatus;
import com.oracle.bmc.vnmonitoring.model.Path;
import com.oracle.bmc.vnmonitoring.model.PathAnalysisWorkRequestResult;
import com.oracle.bmc.vnmonitoring.model.PathAnalyzerTest;
import com.oracle.bmc.vnmonitoring.model.PathAnalyzerTestCollection;
import com.oracle.bmc.vnmonitoring.model.PathAnalyzerTestSummary;
import com.oracle.bmc.vnmonitoring.model.QueryOptions;
import com.oracle.bmc.vnmonitoring.model.RoutingAction;
import com.oracle.bmc.vnmonitoring.model.SecurityAction;
import com.oracle.bmc.vnmonitoring.model.TcpProtocolParameters;
import com.oracle.bmc.vnmonitoring.model.TrafficNode;
import com.oracle.bmc.vnmonitoring.model.TrafficRoute;
import com.oracle.bmc.vnmonitoring.model.VisibleTrafficNode;
import com.oracle.bmc.vnmonitoring.model.WorkRequest;
import com.oracle.bmc.vnmonitoring.model.WorkRequestResult;
import com.oracle.bmc.vnmonitoring.model.WorkRequestResultCollection;
import com.oracle.bmc.vnmonitoring.requests.CreatePathAnalyzerTestRequest;
import com.oracle.bmc.vnmonitoring.requests.DeletePathAnalyzerTestRequest;
import com.oracle.bmc.vnmonitoring.requests.GetPathAnalysisRequest;
import com.oracle.bmc.vnmonitoring.requests.GetWorkRequestRequest;
import com.oracle.bmc.vnmonitoring.requests.ListPathAnalyzerTestsRequest;
import com.oracle.bmc.vnmonitoring.requests.ListWorkRequestResultsRequest;
import com.oracle.bmc.vnmonitoring.responses.CreatePathAnalyzerTestResponse;
import com.oracle.bmc.vnmonitoring.responses.DeletePathAnalyzerTestResponse;
import com.oracle.bmc.vnmonitoring.responses.GetPathAnalysisResponse;
import com.oracle.bmc.vnmonitoring.responses.GetWorkRequestResponse;
import com.oracle.bmc.vnmonitoring.responses.ListPathAnalyzerTestsResponse;
import com.oracle.bmc.vnmonitoring.responses.ListWorkRequestResultsResponse;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciNetworkPathServiceTest {

    private TenantRepository tenantRepository;
    private VnMonitoring vnClient;
    private OciNetworkPathService service;
    private Tenant tenant;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        vnClient = mock(VnMonitoring.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        tenant = new Tenant();
        tenant.setId(21L);
        tenant.setUserName("tokyo-prod");
        tenant.setRegion("ap-tokyo-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");
        tenant.setTenantId("ocid1.user.oc1..bbbb");

        when(tenantRepository.findById(21L)).thenReturn(Optional.of(tenant));
        service = new OciNetworkPathService(tenantRepository, t -> provider, p -> vnClient, 0L, 5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void runAdhocAnalysisParsesReachableAndBlockedHops() {
        when(vnClient.getPathAnalysis(any(GetPathAnalysisRequest.class))).thenReturn(
                GetPathAnalysisResponse.builder().opcWorkRequestId("ocid1.workrequest.oc1..wr1").build()
        );

        when(vnClient.getWorkRequest(any(GetWorkRequestRequest.class)))
                .thenReturn(GetWorkRequestResponse.builder()
                        .workRequest(WorkRequest.builder()
                                .id("ocid1.workrequest.oc1..wr1")
                                .status(OperationStatus.InProgress)
                                .percentComplete(40f)
                                .build())
                        .build())
                .thenReturn(GetWorkRequestResponse.builder()
                        .workRequest(WorkRequest.builder()
                                .id("ocid1.workrequest.oc1..wr1")
                                .status(OperationStatus.Succeeded)
                                .percentComplete(100f)
                                .build())
                        .build());

        VisibleTrafficNode igwNode = VisibleTrafficNode.builder()
                .entityId("ocid1.internetgateway.oc1..igw1")
                .nextHopRoutingAction(ForwardedRoutingAction.builder()
                        .actionType(RoutingAction.ActionType.Explicit)
                        .build())
                .ingressSecurityAction(AllowedSecurityAction.builder()
                        .actionType(SecurityAction.ActionType.Explicit)
                        .build())
                .build();

        VisibleTrafficNode vnicDeniedNode = VisibleTrafficNode.builder()
                .entityId("ocid1.vnic.oc1..vnic1")
                .nextHopRoutingAction(NoRouteRoutingAction.builder()
                        .actionType(RoutingAction.ActionType.Implicit)
                        .noRouteRoutingActionDetails(NoRouteRoutingActionDetails.builder()
                                .evaluatedVcnRouteTableId("ocid1.routetable.oc1..rt1")
                                .build())
                        .build())
                .ingressSecurityAction(DeniedSecurityAction.builder()
                        .actionType(SecurityAction.ActionType.Implicit)
                        .deniedSecurityActionDetails(DeniedSecurityActionDetails.builder()
                                .evaluatedSecurityListIds(Collections.singletonList("ocid1.securitylist.oc1..sl1"))
                                .build())
                        .build())
                .build();

        TrafficRoute forward = TrafficRoute.builder()
                .reachabilityStatus(TrafficRoute.ReachabilityStatus.Unreachable)
                .routeAnalysisDescription("Traffic denied by security list")
                .nodes(Arrays.<TrafficNode>asList(igwNode, vnicDeniedNode))
                .build();

        PathAnalysisWorkRequestResult pathRes = PathAnalysisWorkRequestResult.builder()
                .paths(Collections.singletonList(Path.builder().forwardRoute(forward).build()))
                .build();

        when(vnClient.listWorkRequestResults(any(ListWorkRequestResultsRequest.class))).thenReturn(
                ListWorkRequestResultsResponse.builder()
                        .workRequestResultCollection(WorkRequestResultCollection.builder()
                                .items(Collections.<WorkRequestResult>singletonList(pathRes))
                                .build())
                        .build()
        );

        Map<String, Object> result = service.runAdhocAnalysis(
                21L, "IP", "8.8.8.8", null,
                "IP", "10.0.0.12", null,
                "TCP", null, 22, null, null, true);

        assertEquals("UNREACHABLE", result.get("summaryStatus"));
        assertEquals(Boolean.FALSE, result.get("overallReachable"));
        assertEquals("TCP", result.get("protocol"));
        List<Map<String, Object>> blocking = (List<Map<String, Object>>) result.get("blockingHops");
        assertEquals(1, blocking.size());
        assertEquals("VNIC", blocking.get(0).get("entityType"));
        List<String> reasons = (List<String>) blocking.get(0).get("blockReasons");
        assertTrue(reasons.contains("INGRESS_DENIED"));
        assertTrue(reasons.contains("NO_ROUTE"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listSaveAndDeleteSavedTestsWorkEndToEnd() {
        PathAnalyzerTestSummary active = PathAnalyzerTestSummary.builder()
                .id("ocid1.pathanalyzertest.oc1..t1")
                .displayName("SSH Reachability")
                .protocol(6)
                .sourceEndpoint(IpAddressEndpoint.builder().address("1.1.1.1").build())
                .destinationEndpoint(IpAddressEndpoint.builder().address("10.0.0.5").build())
                .protocolParameters(TcpProtocolParameters.builder().destinationPort(22).build())
                .queryOptions(QueryOptions.builder().isBiDirectionalAnalysis(true).build())
                .lifecycleState(PathAnalyzerTest.LifecycleState.Active)
                .timeCreated(new Date())
                .build();

        PathAnalyzerTestSummary deleted = PathAnalyzerTestSummary.builder()
                .id("ocid1.pathanalyzertest.oc1..t2")
                .displayName("Deleted One")
                .lifecycleState(PathAnalyzerTest.LifecycleState.Deleted)
                .build();

        when(vnClient.listPathAnalyzerTests(any(ListPathAnalyzerTestsRequest.class))).thenReturn(
                ListPathAnalyzerTestsResponse.builder()
                        .pathAnalyzerTestCollection(PathAnalyzerTestCollection.builder()
                                .items(Arrays.asList(active, deleted))
                                .build())
                        .build()
        );

        Map<String, Object> list = service.listSavedTests(21L);
        assertEquals(1, list.get("totalCount"));
        List<Map<String, Object>> tests = (List<Map<String, Object>>) list.get("tests");
        assertEquals("SSH Reachability", tests.get(0).get("displayName"));
        assertEquals("TCP", tests.get(0).get("protocol"));

        when(vnClient.createPathAnalyzerTest(any(CreatePathAnalyzerTestRequest.class))).thenReturn(
                CreatePathAnalyzerTestResponse.builder()
                        .pathAnalyzerTest(PathAnalyzerTest.builder()
                                .id("ocid1.pathanalyzertest.oc1..t3")
                                .displayName("HTTPS Check")
                                .lifecycleState(PathAnalyzerTest.LifecycleState.Active)
                                .build())
                        .build()
        );
        Map<String, Object> saved = service.saveTest(
                21L, "HTTPS Check", "IP", "1.1.1.1", null,
                "IP", "10.0.0.8", null, "TCP", null, 443, null, null, true);
        assertEquals("ocid1.pathanalyzertest.oc1..t3", saved.get("id"));

        when(vnClient.deletePathAnalyzerTest(any(DeletePathAnalyzerTestRequest.class)))
                .thenReturn(DeletePathAnalyzerTestResponse.builder().build());
        service.deleteSavedTest(21L, "ocid1.pathanalyzertest.oc1..t3");
        ArgumentCaptor<DeletePathAnalyzerTestRequest> delCaptor = ArgumentCaptor.forClass(DeletePathAnalyzerTestRequest.class);
        verify(vnClient).deletePathAnalyzerTest(delCaptor.capture());
        assertEquals("ocid1.pathanalyzertest.oc1..t3", delCaptor.getValue().getPathAnalyzerTestId());
    }

    @Test
    void validatesIpProtocolAndPort() {
        assertTrue(OciNetworkPathService.isValidIpAddress("10.0.0.1"));
        assertTrue(OciNetworkPathService.isValidIpAddress("2001:db8::1"));
        assertFalse(OciNetworkPathService.isValidIpAddress("999.1.1.1"));

        assertThrows(IllegalArgumentException.class, () ->
                service.runAdhocAnalysis(21L, "IP", "invalid-ip", null, "IP", "10.0.0.1", null,
                        "TCP", null, 22, null, null, true));
        assertThrows(IllegalArgumentException.class, () ->
                service.runAdhocAnalysis(21L, "IP", "1.1.1.1", null, "IP", "10.0.0.1", null,
                        "TCP", null, 70000, null, null, true));
        assertThrows(IllegalArgumentException.class, () ->
                service.runAdhocAnalysis(21L, "IP", "1.1.1.1", null, "IP", "10.0.0.1", null,
                        "GRE", null, 22, null, null, true));
    }
}
