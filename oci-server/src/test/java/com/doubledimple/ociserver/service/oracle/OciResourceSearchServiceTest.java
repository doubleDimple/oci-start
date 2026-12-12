package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.IScsiVolumeAttachment;
import com.oracle.bmc.core.model.PublicIp;
import com.oracle.bmc.core.model.Volume;
import com.oracle.bmc.core.model.VolumeAttachment;
import com.oracle.bmc.core.requests.ListBootVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListBootVolumesRequest;
import com.oracle.bmc.core.requests.ListPublicIpsRequest;
import com.oracle.bmc.core.requests.ListVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListVolumesRequest;
import com.oracle.bmc.core.responses.ListBootVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListBootVolumesResponse;
import com.oracle.bmc.core.responses.ListPublicIpsResponse;
import com.oracle.bmc.core.responses.ListVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListVolumesResponse;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.model.AvailabilityDomain;
import com.oracle.bmc.identity.requests.ListAvailabilityDomainsRequest;
import com.oracle.bmc.identity.requests.ListCompartmentsRequest;
import com.oracle.bmc.identity.responses.ListAvailabilityDomainsResponse;
import com.oracle.bmc.identity.responses.ListCompartmentsResponse;
import com.oracle.bmc.resourcesearch.ResourceSearch;
import com.oracle.bmc.resourcesearch.model.ResourceSummary;
import com.oracle.bmc.resourcesearch.model.ResourceSummaryCollection;
import com.oracle.bmc.resourcesearch.requests.SearchResourcesRequest;
import com.oracle.bmc.resourcesearch.responses.SearchResourcesResponse;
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

class OciResourceSearchServiceTest {

    @Test
    void auditDetectsOrphanVolumesBootVolumesReservedIpsAndStoppedInstances() {
        TenantRepository repo = mock(TenantRepository.class);
        ResourceSearch search = mock(ResourceSearch.class);
        Blockstorage block = mock(Blockstorage.class);
        Compute compute = mock(Compute.class);
        VirtualNetwork vcn = mock(VirtualNetwork.class);
        Identity identity = mock(Identity.class);

        Tenant tenant = sampleTenant(20L);
        when(repo.findById(20L)).thenReturn(Optional.of(tenant));

        ResourceSummary runningInst = ResourceSummary.builder()
                .resourceType("Instance")
                .identifier("ocid1.instance.oc1..run")
                .displayName("arm-prod")
                .compartmentId(tenant.getTenancy())
                .lifecycleState("RUNNING")
                .timeCreated(new Date())
                .build();
        ResourceSummary stoppedInst = ResourceSummary.builder()
                .resourceType("Instance")
                .identifier("ocid1.instance.oc1..stop")
                .displayName("old-dev")
                .compartmentId(tenant.getTenancy())
                .lifecycleState("STOPPED")
                .timeCreated(new Date())
                .build();
        ResourceSummary bucket = ResourceSummary.builder()
                .resourceType("Bucket")
                .identifier("ocid1.bucket.oc1..b1")
                .displayName("backups")
                .compartmentId(tenant.getTenancy())
                .lifecycleState("ACTIVE")
                .build();

        when(search.searchResources(any(SearchResourcesRequest.class)))
                .thenReturn(SearchResourcesResponse.builder()
                        .resourceSummaryCollection(ResourceSummaryCollection.builder()
                                .items(Arrays.asList(runningInst, stoppedInst, bucket))
                                .build())
                        .build());

        when(identity.listCompartments(any(ListCompartmentsRequest.class)))
                .thenReturn(ListCompartmentsResponse.builder().items(Collections.emptyList()).build());
        when(identity.listAvailabilityDomains(any(ListAvailabilityDomainsRequest.class)))
                .thenReturn(ListAvailabilityDomainsResponse.builder()
                        .items(Collections.singletonList(AvailabilityDomain.builder().name("AD-1").build()))
                        .build());

        // 1 attached volume + 1 orphan block volume (50 GB)
        when(compute.listVolumeAttachments(any(ListVolumeAttachmentsRequest.class)))
                .thenReturn(ListVolumeAttachmentsResponse.builder()
                        .items(Collections.<VolumeAttachment>singletonList(
                                IScsiVolumeAttachment.builder()
                                        .volumeId("vol-attached")
                                        .lifecycleState(VolumeAttachment.LifecycleState.Attached)
                                        .build()))
                        .build());
        when(block.listVolumes(any(ListVolumesRequest.class)))
                .thenReturn(ListVolumesResponse.builder()
                        .items(Arrays.asList(
                                Volume.builder().id("vol-attached").displayName("data-in-use").sizeInGBs(100L)
                                        .lifecycleState(Volume.LifecycleState.Available).compartmentId(tenant.getTenancy()).build(),
                                Volume.builder().id("vol-orphan").displayName("orphan-data").sizeInGBs(50L).vpusPerGB(10L)
                                        .lifecycleState(Volume.LifecycleState.Available).compartmentId(tenant.getTenancy()).build()
                        ))
                        .build());

        // 1 orphan boot volume (47 GB)
        when(compute.listBootVolumeAttachments(any(ListBootVolumeAttachmentsRequest.class)))
                .thenReturn(ListBootVolumeAttachmentsResponse.builder()
                        .items(Collections.singletonList(BootVolumeAttachment.builder()
                                .bootVolumeId("bv-attached")
                                .lifecycleState(BootVolumeAttachment.LifecycleState.Attached)
                                .build()))
                        .build());
        when(block.listBootVolumes(any(ListBootVolumesRequest.class)))
                .thenReturn(ListBootVolumesResponse.builder()
                        .items(Collections.singletonList(
                                BootVolume.builder().id("bv-orphan").displayName("orphan-boot").sizeInGBs(47L)
                                        .lifecycleState(BootVolume.LifecycleState.Available)
                                        .availabilityDomain("AD-1").compartmentId(tenant.getTenancy()).build()
                        ))
                        .build());

        // 1 unassigned reserved public IP + 1 assigned
        when(vcn.listPublicIps(any(ListPublicIpsRequest.class)))
                .thenReturn(ListPublicIpsResponse.builder()
                        .items(Arrays.asList(
                                PublicIp.builder().id("ip-idle").displayName("unused-eip").ipAddress("140.238.1.10")
                                        .lifecycleState(PublicIp.LifecycleState.Available).compartmentId(tenant.getTenancy()).build(),
                                PublicIp.builder().id("ip-used").displayName("prod-eip").ipAddress("140.238.1.11")
                                        .assignedEntityId("ocid1.privateip.oc1..p1")
                                        .lifecycleState(PublicIp.LifecycleState.Assigned).compartmentId(tenant.getTenancy()).build()
                        ))
                        .build());

        OciResourceSearchService service = new OciResourceSearchService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> search,
                p -> block,
                p -> compute,
                p -> vcn,
                p -> identity);

        Map<String, Object> audit = service.auditResources(20L);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) audit.get("summary");
        assertEquals(3, summary.get("totalResources"));
        assertEquals(4, summary.get("idleTotalCount"));
        assertEquals(1, summary.get("unattachedBlockVolumeCount"));
        assertEquals(1, summary.get("unattachedBootVolumeCount"));
        assertEquals(97L, summary.get("unattachedStorageGb"));
        assertEquals(1, summary.get("unassignedPublicIpCount"));
        assertEquals(1, summary.get("stoppedInstanceCount"));
        assertEquals(Boolean.FALSE, summary.get("hasPartialErrors"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) audit.get("idleFindings");
        assertEquals(4, findings.size());
        assertEquals("HIGH", findings.get(0).get("severity"));
    }

    @Test
    void structuredQueryBuilderValidatesAndEscapesInput() {
        assertEquals(
                "query instance resources where lifeCycleState != 'TERMINATED' && lifeCycleState != 'DELETED' && (displayName =~ 'prod\\'1' || identifier = 'prod\\'1')",
                OciResourceSearchService.buildStructuredQuery("Instance", "ACTIVE_ONLY", "prod'1", null)
        );
        assertEquals(
                "query all resources where lifeCycleState = 'STOPPED'",
                OciResourceSearchService.buildStructuredQuery("ALL", "STOPPED", null, null)
        );
        assertThrows(IllegalArgumentException.class, () ->
                OciResourceSearchService.buildStructuredQuery("Instance; drop", "ACTIVE_ONLY", null, null));
        assertThrows(IllegalArgumentException.class, () ->
                OciResourceSearchService.buildStructuredQuery(null, null, null, "delete all resources"));
    }

    private static Tenant sampleTenant(Long id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenancy("ocid1.tenancy.oc1..example");
        tenant.setTenantId("ocid1.user.oc1..example");
        tenant.setRegion("ap-tokyo-1");
        return tenant;
    }
}
