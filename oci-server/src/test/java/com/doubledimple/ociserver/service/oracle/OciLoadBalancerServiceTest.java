package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.model.Subnet;
import com.oracle.bmc.core.requests.ListSubnetsRequest;
import com.oracle.bmc.core.responses.ListSubnetsResponse;
import com.oracle.bmc.loadbalancer.LoadBalancer;
import com.oracle.bmc.loadbalancer.model.Backend;
import com.oracle.bmc.loadbalancer.model.BackendSet;
import com.oracle.bmc.loadbalancer.model.IpAddress;
import com.oracle.bmc.loadbalancer.model.Listener;
import com.oracle.bmc.loadbalancer.model.LoadBalancerHealth;
import com.oracle.bmc.loadbalancer.model.ShapeDetails;
import com.oracle.bmc.loadbalancer.requests.CreateBackendRequest;
import com.oracle.bmc.loadbalancer.requests.CreateLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.DeleteBackendRequest;
import com.oracle.bmc.loadbalancer.requests.DeleteLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.GetLoadBalancerHealthRequest;
import com.oracle.bmc.loadbalancer.requests.ListLoadBalancersRequest;
import com.oracle.bmc.loadbalancer.responses.CreateBackendResponse;
import com.oracle.bmc.loadbalancer.responses.CreateLoadBalancerResponse;
import com.oracle.bmc.loadbalancer.responses.DeleteBackendResponse;
import com.oracle.bmc.loadbalancer.responses.DeleteLoadBalancerResponse;
import com.oracle.bmc.loadbalancer.responses.GetLoadBalancerHealthResponse;
import com.oracle.bmc.loadbalancer.responses.ListLoadBalancersResponse;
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

class OciLoadBalancerServiceTest {

    private TenantRepository tenantRepository;
    private LoadBalancer lbClient;
    private VirtualNetwork vcnClient;
    private OciLoadBalancerService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        lbClient = mock(LoadBalancer.class);
        vcnClient = mock(VirtualNetwork.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        Tenant tenant = new Tenant();
        tenant.setId(51L);
        tenant.setUserName("ashburn-free");
        tenant.setRegion("us-ashburn-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");

        when(tenantRepository.findById(51L)).thenReturn(Optional.of(tenant));
        service = new OciLoadBalancerService(
                tenantRepository,
                t -> provider,
                p -> lbClient,
                p -> vcnClient
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void getOverviewListsFlexibleLbsHealthAndSubnets() {
        com.oracle.bmc.loadbalancer.model.LoadBalancer lb = com.oracle.bmc.loadbalancer.model.LoadBalancer.builder()
                .id("ocid1.loadbalancer.oc1..lb1")
                .displayName("free-web-lb")
                .shapeName("flexible")
                .shapeDetails(ShapeDetails.builder().minimumBandwidthInMbps(10).maximumBandwidthInMbps(10).build())
                .lifecycleState(com.oracle.bmc.loadbalancer.model.LoadBalancer.LifecycleState.Active)
                .isPrivate(false)
                .ipAddresses(Collections.singletonList(IpAddress.builder().ipAddress("129.146.1.10").isPublic(true).build()))
                .listeners(Collections.singletonMap("http", Listener.builder()
                        .name("http").port(80).protocol("HTTP").defaultBackendSetName("default_bs").build()))
                .backendSets(Collections.singletonMap("default_bs", BackendSet.builder()
                        .name("default_bs")
                        .policy("ROUND_ROBIN")
                        .backends(Collections.singletonList(Backend.builder()
                                .name("10.0.0.5:8080").ipAddress("10.0.0.5").port(8080).weight(1).build()))
                        .build()))
                .timeCreated(new Date())
                .build();

        when(lbClient.listLoadBalancers(any(ListLoadBalancersRequest.class))).thenReturn(
                ListLoadBalancersResponse.builder().items(Collections.singletonList(lb)).build()
        );
        when(lbClient.getLoadBalancerHealth(any(GetLoadBalancerHealthRequest.class))).thenReturn(
                GetLoadBalancerHealthResponse.builder()
                        .loadBalancerHealth(LoadBalancerHealth.builder().status(LoadBalancerHealth.Status.Ok).build())
                        .build()
        );
        when(vcnClient.listSubnets(any(ListSubnetsRequest.class))).thenReturn(
                ListSubnetsResponse.builder()
                        .items(Collections.singletonList(Subnet.builder()
                                .id("ocid1.subnet.oc1..sub1")
                                .displayName("public-subnet")
                                .cidrBlock("10.0.0.0/24")
                                .prohibitPublicIpOnVnic(false)
                                .lifecycleState(Subnet.LifecycleState.Available)
                                .build()))
                        .build()
        );

        Map<String, Object> overview = service.getOverview(51L);
        assertEquals(1, overview.get("totalCount"));
        assertEquals(1, overview.get("activeCount"));
        assertEquals(1, overview.get("healthyCount"));
        assertEquals(1, overview.get("freeTierCount"));

        List<Map<String, Object>> lbs = (List<Map<String, Object>>) overview.get("loadBalancers");
        assertEquals("OK", lbs.get(0).get("healthStatus"));
        assertEquals(Boolean.TRUE, lbs.get(0).get("isFreeTierEligible"));
        List<Map<String, Object>> subnets = (List<Map<String, Object>>) overview.get("candidateSubnets");
        assertEquals(1, subnets.size());
        assertEquals("public-subnet", subnets.get(0).get("displayName"));
    }

    @Test
    void createManageBackendsAndDeleteWorkAndValidate() {
        when(lbClient.createLoadBalancer(any(CreateLoadBalancerRequest.class))).thenReturn(
                CreateLoadBalancerResponse.builder().opcWorkRequestId("ocid1.workrequest.oc1..wr1").build()
        );
        Map<String, Object> created = service.createLoadBalancer(
                51L, "free-lb", Collections.singletonList("ocid1.subnet.oc1..sub1"),
                false, 10, 10, 80, "HTTP", "10.0.0.5", 8080, "/health");
        assertEquals(Boolean.TRUE, created.get("isAlwaysFreeShape"));

        ArgumentCaptor<CreateLoadBalancerRequest> cap = ArgumentCaptor.forClass(CreateLoadBalancerRequest.class);
        verify(lbClient).createLoadBalancer(cap.capture());
        assertEquals("flexible", cap.getValue().getCreateLoadBalancerDetails().getShapeName());
        assertEquals(Integer.valueOf(10),
                cap.getValue().getCreateLoadBalancerDetails().getShapeDetails().getMaximumBandwidthInMbps());

        when(lbClient.createBackend(any(CreateBackendRequest.class))).thenReturn(
                CreateBackendResponse.builder().opcWorkRequestId("wr2").build()
        );
        Map<String, Object> added = service.addBackend(51L, "ocid1.loadbalancer.oc1..lb1", "default_bs", "10.0.0.6", 8080, 1);
        assertEquals("10.0.0.6:8080", added.get("backendName"));

        when(lbClient.deleteBackend(any(DeleteBackendRequest.class))).thenReturn(DeleteBackendResponse.builder().build());
        service.removeBackend(51L, "ocid1.loadbalancer.oc1..lb1", "default_bs", "10.0.0.6:8080");
        verify(lbClient).deleteBackend(any(DeleteBackendRequest.class));

        when(lbClient.deleteLoadBalancer(any(DeleteLoadBalancerRequest.class))).thenReturn(DeleteLoadBalancerResponse.builder().build());
        service.deleteLoadBalancer(51L, "ocid1.loadbalancer.oc1..lb1");
        verify(lbClient).deleteLoadBalancer(any(DeleteLoadBalancerRequest.class));

        assertThrows(IllegalArgumentException.class, () ->
                service.createLoadBalancer(51L, "bad-bw", Collections.singletonList("ocid1.subnet.oc1..sub1"),
                        false, 5, 10, 80, "HTTP", null, null, null));
        assertTrue(true);
    }
}
