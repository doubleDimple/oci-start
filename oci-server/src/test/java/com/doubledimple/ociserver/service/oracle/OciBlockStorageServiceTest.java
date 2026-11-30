package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.oracle.bmc.Region;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.model.AttachParavirtualizedVolumeDetails;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.BootVolumeBackup;
import com.oracle.bmc.core.model.CreateBootVolumeBackupDetails;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.Volume;
import com.oracle.bmc.core.model.VolumeAttachment;
import com.oracle.bmc.core.model.VolumeBackup;
import com.oracle.bmc.core.requests.AttachVolumeRequest;
import com.oracle.bmc.core.requests.CopyBootVolumeBackupRequest;
import com.oracle.bmc.core.requests.CreateBootVolumeBackupRequest;
import com.oracle.bmc.core.requests.CreateVolumeRequest;
import com.oracle.bmc.core.requests.DeleteBootVolumeRequest;
import com.oracle.bmc.core.requests.DetachVolumeRequest;
import com.oracle.bmc.core.requests.ListBootVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListBootVolumeBackupsRequest;
import com.oracle.bmc.core.requests.ListBootVolumesRequest;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.requests.ListVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListVolumeBackupsRequest;
import com.oracle.bmc.core.requests.ListVolumesRequest;
import com.oracle.bmc.core.responses.AttachVolumeResponse;
import com.oracle.bmc.core.responses.CopyBootVolumeBackupResponse;
import com.oracle.bmc.core.responses.CreateBootVolumeBackupResponse;
import com.oracle.bmc.core.responses.CreateVolumeResponse;
import com.oracle.bmc.core.responses.ListBootVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListBootVolumeBackupsResponse;
import com.oracle.bmc.core.responses.ListBootVolumesResponse;
import com.oracle.bmc.core.responses.ListInstancesResponse;
import com.oracle.bmc.core.responses.ListVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListVolumeBackupsResponse;
import com.oracle.bmc.core.responses.ListVolumesResponse;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.model.AvailabilityDomain;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.ListAvailabilityDomainsRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.identity.responses.ListAvailabilityDomainsResponse;
import com.oracle.bmc.identity.responses.ListRegionSubscriptionsResponse;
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

class OciBlockStorageServiceTest {

    private TenantRepository tenantRepository;
    private Blockstorage blockstorage;
    private Compute compute;
    private Identity identity;
    private SimpleAuthenticationDetailsProvider provider;
    private OciBlockStorageService service;
    private Tenant tenant;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        blockstorage = mock(Blockstorage.class);
        compute = mock(Compute.class);
        identity = mock(Identity.class);
        provider = mock(SimpleAuthenticationDetailsProvider.class);

        when(provider.getTenantId()).thenReturn("ocid1.tenancy.oc1..root");
        when(provider.getRegion()).thenReturn(Region.US_SANJOSE_1);

        tenant = new Tenant();
        tenant.setId(42L);
        tenant.setCloudType(1);
        tenant.setDefName("SanJose-Prod");
        tenant.setRegion("us-sanjose-1");
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        service = new OciBlockStorageService(
                tenantRepository,
                t -> provider,
                p -> blockstorage,
                p -> compute,
                p -> identity,
                (t, root) -> Collections.singletonList(root)
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void getOverviewAggregatesVolumesBackupsAttachmentsAndFreeTierSummary() {
        when(identity.listAvailabilityDomains(any(ListAvailabilityDomainsRequest.class)))
                .thenReturn(ListAvailabilityDomainsResponse.builder()
                        .items(Collections.singletonList(
                                AvailabilityDomain.builder().name("AD-1").compartmentId("ocid1.tenancy.oc1..root").build()))
                        .build());
        when(identity.listRegionSubscriptions(any(ListRegionSubscriptionsRequest.class)))
                .thenReturn(ListRegionSubscriptionsResponse.builder()
                        .items(Arrays.asList(
                                RegionSubscription.builder().regionName("us-sanjose-1").isHomeRegion(true).build(),
                                RegionSubscription.builder().regionName("us-phoenix-1").isHomeRegion(false).build()))
                        .build());

        Instance inst = Instance.builder()
                .id("ocid1.instance.oc1..inst1")
                .displayName("arm-node-1")
                .availabilityDomain("AD-1")
                .compartmentId("ocid1.tenancy.oc1..root")
                .lifecycleState(Instance.LifecycleState.Running)
                .shape("VM.Standard.A1.Flex")
                .build();
        when(compute.listInstances(any(ListInstancesRequest.class)))
                .thenReturn(ListInstancesResponse.builder().items(Collections.singletonList(inst)).build());

        VolumeAttachment volAtt = mock(VolumeAttachment.class);
        when(volAtt.getId()).thenReturn("ocid1.volumeattachment.oc1..att1");
        when(volAtt.getVolumeId()).thenReturn("ocid1.volume.oc1..v1");
        when(volAtt.getInstanceId()).thenReturn("ocid1.instance.oc1..inst1");
        when(volAtt.getLifecycleState()).thenReturn(VolumeAttachment.LifecycleState.Attached);
        when(volAtt.getDevice()).thenReturn("/dev/oracleoci/oraclevdb");
        when(volAtt.getIsReadOnly()).thenReturn(false);
        when(compute.listVolumeAttachments(any(ListVolumeAttachmentsRequest.class)))
                .thenReturn(ListVolumeAttachmentsResponse.builder().items(Collections.singletonList(volAtt)).build());

        BootVolumeAttachment bvAtt = BootVolumeAttachment.builder()
                .id("ocid1.bootvolumeattachment.oc1..batt1")
                .bootVolumeId("ocid1.bootvolume.oc1..bv1")
                .instanceId("ocid1.instance.oc1..inst1")
                .lifecycleState(BootVolumeAttachment.LifecycleState.Attached)
                .build();
        when(compute.listBootVolumeAttachments(any(ListBootVolumeAttachmentsRequest.class)))
                .thenReturn(ListBootVolumeAttachmentsResponse.builder().items(Collections.singletonList(bvAtt)).build());

        Volume activeVol = Volume.builder()
                .id("ocid1.volume.oc1..v1")
                .displayName("data-disk-1")
                .availabilityDomain("AD-1")
                .compartmentId("ocid1.tenancy.oc1..root")
                .sizeInGBs(50L)
                .vpusPerGB(10L)
                .lifecycleState(Volume.LifecycleState.Available)
                .timeCreated(new Date())
                .build();
        Volume terminatedVol = Volume.builder()
                .id("ocid1.volume.oc1..v-old")
                .displayName("deleted-disk")
                .sizeInGBs(100L)
                .lifecycleState(Volume.LifecycleState.Terminated)
                .build();
        when(blockstorage.listVolumes(any(ListVolumesRequest.class)))
                .thenReturn(ListVolumesResponse.builder().items(Arrays.asList(activeVol, terminatedVol)).build());

        BootVolume bv1 = BootVolume.builder()
                .id("ocid1.bootvolume.oc1..bv1")
                .displayName("arm-node-1-boot")
                .availabilityDomain("AD-1")
                .compartmentId("ocid1.tenancy.oc1..root")
                .sizeInGBs(47L)
                .vpusPerGB(10L)
                .lifecycleState(BootVolume.LifecycleState.Available)
                .timeCreated(new Date())
                .build();
        when(blockstorage.listBootVolumes(any(ListBootVolumesRequest.class)))
                .thenReturn(ListBootVolumesResponse.builder().items(Collections.singletonList(bv1)).build());

        BootVolumeBackup bvb = BootVolumeBackup.builder()
                .id("ocid1.bootvolumebackup.oc1..bvb1")
                .displayName("snap-before-upgrade")
                .bootVolumeId("ocid1.bootvolume.oc1..bv1")
                .sizeInGBs(47L)
                .uniqueSizeInGBs(12L)
                .type(BootVolumeBackup.Type.Incremental)
                .sourceType(BootVolumeBackup.SourceType.Manual)
                .lifecycleState(BootVolumeBackup.LifecycleState.Available)
                .timeCreated(new Date())
                .build();
        when(blockstorage.listBootVolumeBackups(any(ListBootVolumeBackupsRequest.class)))
                .thenReturn(ListBootVolumeBackupsResponse.builder().items(Collections.singletonList(bvb)).build());

        VolumeBackup vb = VolumeBackup.builder()
                .id("ocid1.volumebackup.oc1..vb1")
                .displayName("data-disk-snap-1")
                .volumeId("ocid1.volume.oc1..v1")
                .sizeInGBs(50L)
                .uniqueSizeInGBs(8L)
                .type(VolumeBackup.Type.Full)
                .sourceType(VolumeBackup.SourceType.Manual)
                .lifecycleState(VolumeBackup.LifecycleState.Available)
                .timeCreated(new Date())
                .build();
        when(blockstorage.listVolumeBackups(any(ListVolumeBackupsRequest.class)))
                .thenReturn(ListVolumeBackupsResponse.builder().items(Collections.singletonList(vb)).build());

        Map<String, Object> overview = service.getOverview(42L);
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        List<Map<String, Object>> blockVolumes = (List<Map<String, Object>>) overview.get("blockVolumes");
        List<Map<String, Object>> bootBackups = (List<Map<String, Object>>) overview.get("bootVolumeBackups");

        assertEquals(1, blockVolumes.size());
        assertEquals("arm-node-1", blockVolumes.get(0).get("attachedInstanceName"));
        assertEquals(Boolean.TRUE, blockVolumes.get(0).get("attached"));

        assertEquals(1, bootBackups.size());
        assertEquals("arm-node-1-boot", bootBackups.get(0).get("bootVolumeName"));

        assertEquals(97L, summary.get("totalStorageGb"));
        assertEquals(200, summary.get("freeStorageLimitGb"));
        assertEquals(2, summary.get("totalBackupCount"));
        assertEquals(5, summary.get("freeBackupLimit"));
        assertEquals(20L, summary.get("totalBackupUniqueGb"));
    }

    @Test
    void createBlockVolumeValidatesBoundsAndSupportsBackupRestore() {
        assertThrows(IllegalArgumentException.class, () ->
                service.createBlockVolume(42L, null, "AD-1", "too-small", 30L, 10L, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createBlockVolume(42L, null, "AD-1", "bad-vpus", 50L, 15L, null));

        Volume created = Volume.builder()
                .id("ocid1.volume.oc1..new1")
                .displayName("restored-vol")
                .availabilityDomain("AD-1")
                .sizeInGBs(50L)
                .vpusPerGB(10L)
                .lifecycleState(Volume.LifecycleState.Provisioning)
                .build();
        when(blockstorage.createVolume(any(CreateVolumeRequest.class)))
                .thenReturn(CreateVolumeResponse.builder().volume(created).build());

        Map<String, Object> resp = service.createBlockVolume(
                42L, null, "AD-1", "restored-vol", 50L, 10L, "ocid1.volumebackup.oc1..vb1");
        assertEquals("ocid1.volume.oc1..new1", resp.get("id"));

        ArgumentCaptor<CreateVolumeRequest> captor = ArgumentCaptor.forClass(CreateVolumeRequest.class);
        verify(blockstorage).createVolume(captor.capture());
        assertEquals("ocid1.volumebackup.oc1..vb1", captor.getValue().getCreateVolumeDetails().getVolumeBackupId());
        assertEquals(50L, captor.getValue().getCreateVolumeDetails().getSizeInGBs());
    }

    @Test
    void attachAndDetachUseParavirtualizedAttachment() {
        VolumeAttachment att = mock(VolumeAttachment.class);
        when(att.getId()).thenReturn("ocid1.volumeattachment.oc1..pv1");
        when(att.getVolumeId()).thenReturn("ocid1.volume.oc1..v1");
        when(att.getInstanceId()).thenReturn("ocid1.instance.oc1..inst1");
        when(att.getLifecycleState()).thenReturn(VolumeAttachment.LifecycleState.Attaching);
        when(att.getIsReadOnly()).thenReturn(true);
        when(compute.attachVolume(any(AttachVolumeRequest.class)))
                .thenReturn(AttachVolumeResponse.builder().volumeAttachment(att).build());

        Map<String, Object> result = service.attachBlockVolume(
                42L, "ocid1.volume.oc1..v1", "ocid1.instance.oc1..inst1", "pv-attach", true, false);
        assertEquals("ocid1.volumeattachment.oc1..pv1", result.get("id"));

        ArgumentCaptor<AttachVolumeRequest> reqCaptor = ArgumentCaptor.forClass(AttachVolumeRequest.class);
        verify(compute).attachVolume(reqCaptor.capture());
        assertTrue(reqCaptor.getValue().getAttachVolumeDetails() instanceof AttachParavirtualizedVolumeDetails);
        assertTrue(Boolean.TRUE.equals(reqCaptor.getValue().getAttachVolumeDetails().getIsReadOnly()));

        service.detachBlockVolume(42L, "ocid1.volumeattachment.oc1..pv1");
        verify(compute).detachVolume(any(DetachVolumeRequest.class));
    }

    @Test
    void bootVolumeBackupAndPermissionEnforcementWorkAsExpected() {
        BootVolumeBackup created = BootVolumeBackup.builder()
                .id("ocid1.bootvolumebackup.oc1..snap1")
                .displayName("full-snap")
                .bootVolumeId("ocid1.bootvolume.oc1..bv1")
                .type(BootVolumeBackup.Type.Full)
                .lifecycleState(BootVolumeBackup.LifecycleState.Creating)
                .build();
        when(blockstorage.createBootVolumeBackup(any(CreateBootVolumeBackupRequest.class)))
                .thenReturn(CreateBootVolumeBackupResponse.builder().bootVolumeBackup(created).build());
        when(blockstorage.copyBootVolumeBackup(any(CopyBootVolumeBackupRequest.class)))
                .thenReturn(CopyBootVolumeBackupResponse.builder().bootVolumeBackup(created).build());

        Map<String, Object> snap = service.createBootVolumeBackup(42L, "ocid1.bootvolume.oc1..bv1", "full-snap", "FULL");
        assertEquals("ocid1.bootvolumebackup.oc1..snap1", snap.get("id"));

        ArgumentCaptor<CreateBootVolumeBackupRequest> snapCaptor = ArgumentCaptor.forClass(CreateBootVolumeBackupRequest.class);
        verify(blockstorage).createBootVolumeBackup(snapCaptor.capture());
        assertEquals(CreateBootVolumeBackupDetails.Type.Full, snapCaptor.getValue().getCreateBootVolumeBackupDetails().getType());

        service.copyBootVolumeBackup(42L, "ocid1.bootvolumebackup.oc1..snap1", "us-phoenix-1", "phoenix-copy");
        ArgumentCaptor<CopyBootVolumeBackupRequest> copyCaptor = ArgumentCaptor.forClass(CopyBootVolumeBackupRequest.class);
        verify(blockstorage).copyBootVolumeBackup(copyCaptor.capture());
        assertEquals("us-phoenix-1", copyCaptor.getValue().getCopyBootVolumeBackupDetails().getDestinationRegion());

        // Managed tenant without BOOT_VOLUME_DELETE or VOLUME_MANAGE must be rejected
        tenant.setPermissionMode(OciPermissions.MODE);
        tenant.setPermissionsJson("[\"BASIC_READ\"]");
        assertThrows(OciPermissionDeniedException.class, () ->
                service.deleteBootVolume(42L, "ocid1.bootvolume.oc1..bv1"));
        assertThrows(OciPermissionDeniedException.class, () ->
                service.createBlockVolume(42L, null, "AD-1", "denied", 50L, 10L, null));

        // Grant BOOT_VOLUME_DELETE allows boot volume deletion
        tenant.setPermissionsJson("[\"BASIC_READ\",\"BOOT_VOLUME_DELETE\"]");
        service.deleteBootVolume(42L, "ocid1.bootvolume.oc1..bv1");
        verify(blockstorage).deleteBootVolume(any(DeleteBootVolumeRequest.class));
        assertFalse(OciPermissions.allows(tenant, "VOLUME_MANAGE"));
    }
}
