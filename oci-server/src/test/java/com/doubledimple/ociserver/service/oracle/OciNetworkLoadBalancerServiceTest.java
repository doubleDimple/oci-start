package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.model.Subnet;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.requests.ListPublicIpsRequest;
import com.oracle.bmc.core.requests.ListSubnetsRequest;
import com.oracle.bmc.core.responses.ListInstancesResponse;
import com.oracle.bmc.core.responses.ListPublicIpsResponse;
import com.oracle.bmc.core.responses.ListSubnetsResponse;
import com.oracle.bmc.networkloadbalancer.NetworkLoadBalancer;
import com.oracle.bmc.networkloadbalancer.model.Backend;
import com.oracle.bmc.networkloadbalancer.model.BackendSet;
import com.oracle.bmc.networkloadbalancer.model.IpAddress;
import com.oracle.bmc.networkloadbalancer.model.LifecycleState;
import com.oracle.bmc.networkloadbalancer.model.Listener;
import com.oracle.bmc.networkloadbalancer.model.ListenerProtocols;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancerCollection;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancerHealth;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancerSummary;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancingPolicy;
import com.oracle.bmc.networkloadbalancer.requests.CreateBackendSetRequest;
import com.oracle.bmc.networkloadbalancer.requests.CreateListenerRequest;
import com.oracle.bmc.networkloadbalancer.requests.CreateNetworkLoadBalancerRequest;
import com.oracle.bmc.networkloadbalancer.requests.GetNetworkLoadBalancerHealthRequest;
import com.oracle.bmc.networkloadbalancer.requests.ListNetworkLoadBalancersRequest;
import com.oracle.bmc.networkloadbalancer.responses.CreateNetworkLoadBalancerResponse;
import com.oracle.bmc.networkloadbalancer.responses.GetNetworkLoadBalancerHealthResponse;
import com.oracle.bmc.networkloadbalancer.responses.ListNetworkLoadBalancersResponse;
import org.junit.jupiter.api.Test;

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

class OciNetworkLoadBalancerServiceTest {

    @Test
    void overviewAggregatesActiveNlbsHealthAndSubnets() {
        TenantRepository repo = mock(TenantRepository.class);
        NetworkLoadBalancer nlbClient = mock(NetworkLoadBalancer.class);
        VirtualNetwork vcnClient = mock(VirtualNetwork.class);
        Compute computeClient = mock(Compute.class);
        Tenant tenant = sampleTenant(20L, null, null);
        when(repo.findById(20L)).thenReturn(Optional.of(tenant));

        Backend backend = Backend.builder().name("10.0.0.5:80").ipAddress("10.0.0.5").port(80).weight(1).build();
        BackendSet bs = BackendSet.builder()
                .name("web-bs")
                .policy(NetworkLoadBalancingPolicy.FiveTuple)
                .backends(Collections.singletonList(backend))
                .build();
        Listener listener = Listener.builder()
                .name("http-80")
                .port(80)
                .protocol(ListenerProtocols.Tcp)
                .defaultBackendSetName("web-bs")
                .build();
        NetworkLoadBalancerSummary summaryItem = NetworkLoadBalancerSummary.builder()
                .id("ocid1.networkloadbalancer.oc1..nlb1")
                .displayName("free-nlb")
                .lifecycleState(LifecycleState.Active)
                .isPrivate(false)
                .subnetId("ocid1.subnet.oc1..sub1")
                .ipAddresses(Collections.singletonList(IpAddress.builder().ipAddress("129.146.1.10").isPublic(true).build()))
                .listeners(Collections.singletonMap("http-80", listener))
                .backendSets(Collections.singletonMap("web-bs", bs))
                .timeCreated(new Date())
                .build();

        when(nlbClient.listNetworkLoadBalancers(any(ListNetworkLoadBalancersRequest.class)))
                .thenReturn(ListNetworkLoadBalancersResponse.builder()
                        .networkLoadBalancerCollection(NetworkLoadBalancerCollection.builder()
                                .items(Collections.singletonList(summaryItem))
                                .build())
                        .build());
        when(nlbClient.getNetworkLoadBalancerHealth(any(GetNetworkLoadBalancerHealthRequest.class)))
                .thenReturn(GetNetworkLoadBalancerHealthResponse.builder()
                        .networkLoadBalancerHealth(NetworkLoadBalancerHealth.builder()
                                .status(NetworkLoadBalancerHealth.Status.Ok)
                                .build())
                        .build());
        when(vcnClient.listSubnets(any(ListSubnetsRequest.class)))
                .thenReturn(ListSubnetsResponse.builder()
                        .items(Collections.singletonList(Subnet.builder()
                                .id("ocid1.subnet.oc1..sub1")
                                .displayName("public-subnet")
                                .cidrBlock("10.0.0.0/24")
                                .prohibitPublicIpOnVnic(false)
                                .lifecycleState(Subnet.LifecycleState.Available)
                                .build()))
                        .build());
        when(vcnClient.listPublicIps(any(ListPublicIpsRequest.class)))
                .thenReturn(ListPublicIpsResponse.builder().items(Collections.emptyList()).build());
        when(computeClient.listInstances(any(ListInstancesRequest.class)))
                .thenReturn(ListInstancesResponse.builder().items(Collections.emptyList()).build());

        OciNetworkLoadBalancerService service = new OciNetworkLoadBalancerService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> nlbClient,
                p -> vcnClient,
                p -> computeClient
        );

        Map<String, Object> overview = service.getOverview(20L);
        assertEquals("ocid1.tenancy.oc1..example", overview.get("tenancyId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("totalCount"));
        assertEquals(1, summary.get("activeCount"));
        assertEquals(1, summary.get("publicCount"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nlbs = (List<Map<String, Object>>) overview.get("nlbs");
        assertEquals("OK", nlbs.get(0).get("healthStatus"));
        assertEquals(1, nlbs.get(0).get("listenerCount"));
        assertEquals(1, nlbs.get(0).get("backendCount"));
    }

    @Test
    void createOperationsValidatePortsAndEnforceNetworkManagePermission() {
        TenantRepository repo = mock(TenantRepository.class);
        NetworkLoadBalancer nlbClient = mock(NetworkLoadBalancer.class);
        VirtualNetwork vcnClient = mock(VirtualNetwork.class);
        Compute computeClient = mock(Compute.class);

        Tenant readOnly = sampleTenant(21L, "managed-v1", "[\"BASIC_READ\"]");
        when(repo.findById(21L)).thenReturn(Optional.of(readOnly));

        OciNetworkLoadBalancerService service = new OciNetworkLoadBalancerService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> nlbClient,
                p -> vcnClient,
                p -> computeClient
        );

        assertThrows(OciPermissionDeniedException.class,
                () -> service.createNlb(21L, "nlb", "sub-1", false, null, false));

        Tenant full = sampleTenant(22L, null, null);
        when(repo.findById(22L)).thenReturn(Optional.of(full));
        when(nlbClient.createNetworkLoadBalancer(any(CreateNetworkLoadBalancerRequest.class)))
                .thenReturn(CreateNetworkLoadBalancerResponse.builder()
                        .opcWorkRequestId("wr-1")
                        .networkLoadBalancer(com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancer.builder()
                                .id("nlb-new")
                                .displayName("nlb-new")
                                .build())
                        .build());

        Map<String, Object> created = service.createNlb(22L, "nlb-new", "sub-1", false, "res-ip-1", false);
        assertEquals("nlb-new", created.get("id"));
        assertEquals("wr-1", created.get("workRequestId"));

        // Port 0 only valid for ANY
        assertThrows(IllegalArgumentException.class,
                () -> service.createListener(22L, "nlb-new", "bad", "bs1", 0, "TCP"));

        service.createBackendSet(22L, "nlb-new", "bs1", "FIVE_TUPLE", true, "TCP", 80, null, 10000, 3000, 3);
        verify(nlbClient).createBackendSet(any(CreateBackendSetRequest.class));

        service.createListener(22L, "nlb-new", "l1", "bs1", 443, "TCP");
        verify(nlbClient).createListener(any(CreateListenerRequest.class));
    }

    private static Tenant sampleTenant(Long id, String mode, String permissionsJson) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenancy("ocid1.tenancy.oc1..example");
        tenant.setTenantId("ocid1.user.oc1..example");
        tenant.setRegion("us-sanjose-1");
        tenant.setPermissionMode(mode);
        tenant.setPermissionsJson(permissionsJson);
        return tenant;
    }
}
