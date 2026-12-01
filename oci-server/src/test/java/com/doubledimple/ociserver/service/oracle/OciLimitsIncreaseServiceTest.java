package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.identity.responses.ListRegionSubscriptionsResponse;
import com.oracle.bmc.limits.Limits;
import com.oracle.bmc.limits.model.LimitValueSummary;
import com.oracle.bmc.limits.requests.ListLimitValuesRequest;
import com.oracle.bmc.limits.responses.ListLimitValuesResponse;
import com.oracle.bmc.limitsincrease.LimitsIncrease;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseItemRequest;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequest;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequestCollection;
import com.oracle.bmc.limitsincrease.model.LimitsIncreaseRequestSummary;
import com.oracle.bmc.limitsincrease.requests.CancelLimitsIncreaseRequestRequest;
import com.oracle.bmc.limitsincrease.requests.CreateLimitsIncreaseRequestRequest;
import com.oracle.bmc.limitsincrease.requests.ListLimitsIncreaseRequestsRequest;
import com.oracle.bmc.limitsincrease.responses.CancelLimitsIncreaseRequestResponse;
import com.oracle.bmc.limitsincrease.responses.CreateLimitsIncreaseRequestResponse;
import com.oracle.bmc.limitsincrease.responses.ListLimitsIncreaseRequestsResponse;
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

class OciLimitsIncreaseServiceTest {

    @Test
    void overviewResolvesHomeRegionAndRegionLimitAndRequests() {
        TenantRepository repo = mock(TenantRepository.class);
        LimitsIncrease increaseClient = mock(LimitsIncrease.class);
        Identity identityClient = mock(Identity.class);
        Limits limitsClient = mock(Limits.class);

        Tenant tenant = sampleTenant(50L);
        when(repo.findById(50L)).thenReturn(Optional.of(tenant));

        when(identityClient.listRegionSubscriptions(any(ListRegionSubscriptionsRequest.class)))
                .thenReturn(ListRegionSubscriptionsResponse.builder().items(Arrays.asList(
                        RegionSubscription.builder().regionName("us-sanjose-1").regionKey("SJC").isHomeRegion(true).status(RegionSubscription.Status.Ready).build(),
                        RegionSubscription.builder().regionName("us-ashburn-1").regionKey("IAD").isHomeRegion(false).status(RegionSubscription.Status.Ready).build()
                )).build());

        when(limitsClient.listLimitValues(any(ListLimitValuesRequest.class)))
                .thenReturn(ListLimitValuesResponse.builder().items(Collections.singletonList(
                        LimitValueSummary.builder().name("subscribed-region-count").value(3L).build()
                )).build());

        LimitsIncreaseRequestSummary req1 = LimitsIncreaseRequestSummary.builder()
                .id("ocid1.limitsincreaserequest.oc1..r1")
                .displayName("Expand to 5 regions")
                .lifecycleState(LimitsIncreaseRequest.LifecycleState.InProgress)
                .itemsInRequest(1L)
                .justification("Need multi-region HA")
                .timeCreated(new Date())
                .build();
        LimitsIncreaseRequestSummary req2 = LimitsIncreaseRequestSummary.builder()
                .id("ocid1.limitsincreaserequest.oc1..r2")
                .displayName("Initial region boost")
                .lifecycleState(LimitsIncreaseRequest.LifecycleState.Succeeded)
                .itemsInRequest(1L)
                .timeCreated(new Date())
                .build();
        when(increaseClient.listLimitsIncreaseRequests(any(ListLimitsIncreaseRequestsRequest.class)))
                .thenReturn(ListLimitsIncreaseRequestsResponse.builder()
                        .limitsIncreaseRequestCollection(LimitsIncreaseRequestCollection.builder()
                                .items(Arrays.asList(req1, req2))
                                .build())
                        .build());

        OciLimitsIncreaseService service = new OciLimitsIncreaseService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> increaseClient, p -> identityClient, p -> limitsClient);

        Map<String, Object> overview = service.getOverview(50L);
        assertEquals("us-sanjose-1", overview.get("homeRegion"));
        verify(increaseClient).setRegion("us-sanjose-1");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(2, summary.get("subscribedRegionCount"));
        assertEquals(3L, summary.get("currentRegionLimit"));
        assertEquals(2, summary.get("totalRequests"));
        assertEquals(1, summary.get("inProgressCount"));
        assertEquals(1, summary.get("succeededCount"));
    }

    @Test
    void createAndCancelRegionLimitIncreaseRequest() {
        TenantRepository repo = mock(TenantRepository.class);
        LimitsIncrease increaseClient = mock(LimitsIncrease.class);
        Identity identityClient = mock(Identity.class);
        Limits limitsClient = mock(Limits.class);

        Tenant tenant = sampleTenant(51L);
        when(repo.findById(51L)).thenReturn(Optional.of(tenant));

        when(identityClient.listRegionSubscriptions(any(ListRegionSubscriptionsRequest.class)))
                .thenReturn(ListRegionSubscriptionsResponse.builder().items(Collections.singletonList(
                        RegionSubscription.builder().regionName("us-phoenix-1").regionKey("PHX").isHomeRegion(true).status(RegionSubscription.Status.Ready).build()
                )).build());

        LimitsIncreaseRequest created = LimitsIncreaseRequest.builder()
                .id("ocid1.limitsincreaserequest.oc1..new1")
                .displayName("Expand Subscribed Regions")
                .compartmentId("ocid1.tenancy.oc1..example")
                .lifecycleState(LimitsIncreaseRequest.LifecycleState.Accepted)
                .justification("Expanding DR deployment")
                .limitsIncreaseItemRequests(Collections.singletonList(
                        LimitsIncreaseItemRequest.builder()
                                .id("item-1")
                                .serviceName("regions")
                                .limitName("subscribed-region-count")
                                .region("us-phoenix-1")
                                .currentValue(1L)
                                .value(5L)
                                .lifecycleState(LimitsIncreaseItemRequest.LifecycleState.Accepted)
                                .build()
                ))
                .build();
        when(increaseClient.createLimitsIncreaseRequest(any(CreateLimitsIncreaseRequestRequest.class)))
                .thenReturn(CreateLimitsIncreaseRequestResponse.builder().limitsIncreaseRequest(created).build());
        when(increaseClient.cancelLimitsIncreaseRequest(any(CancelLimitsIncreaseRequestRequest.class)))
                .thenReturn(CancelLimitsIncreaseRequestResponse.builder().build());

        OciLimitsIncreaseService service = new OciLimitsIncreaseService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> increaseClient, p -> identityClient, p -> limitsClient);

        Map<String, Object> result = service.createRequest(
                51L, "Expand Subscribed Regions", "regions", "subscribed-region-count",
                null, null, 5L, "Expanding DR deployment", null);
        assertEquals("ocid1.limitsincreaserequest.oc1..new1", result.get("id"));
        assertEquals("ACCEPTED", result.get("lifecycleState"));

        ArgumentCaptor<CreateLimitsIncreaseRequestRequest> captor = ArgumentCaptor.forClass(CreateLimitsIncreaseRequestRequest.class);
        verify(increaseClient).createLimitsIncreaseRequest(captor.capture());
        assertEquals("ocid1.tenancy.oc1..example", captor.getValue().getCreateLimitsIncreaseRequestDetails().getCompartmentId());
        assertEquals(Long.valueOf(5L), captor.getValue().getCreateLimitsIncreaseRequestDetails().getLimitsIncreaseItemRequests().get(0).getValue());
        assertEquals("us-phoenix-1", captor.getValue().getCreateLimitsIncreaseRequestDetails().getLimitsIncreaseItemRequests().get(0).getRegion());

        // Validation guards
        assertThrows(IllegalArgumentException.class, () ->
                service.createRequest(51L, "Bad", "regions", "subscribed-region-count", null, null, 0L, "Reason", null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createRequest(51L, "Bad", "regions", "subscribed-region-count", null, null, 5L, "   ", null));

        // Cancel works
        Map<String, Object> canceled = service.cancelRequest(51L, "ocid1.limitsincreaserequest.oc1..new1");
        assertEquals("CANCELED", canceled.get("lifecycleState"));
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
