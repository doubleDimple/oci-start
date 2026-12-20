package com.doubledimple.ociserver.service.impl;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.controller.TenantController;
import com.doubledimple.ociserver.pojo.request.BootVolumeUpdateRequest;
import com.doubledimple.ociserver.service.TenantService;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputePaginators;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.UpdateBootVolumeDetails;
import com.oracle.bmc.core.requests.UpdateBootVolumeRequest;
import com.oracle.bmc.core.responses.GetBootVolumeResponse;
import com.oracle.bmc.core.responses.GetInstanceResponse;
import com.oracle.bmc.core.responses.UpdateBootVolumeResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantBootVolumeVpuTest {

    private static final String VOLUME = "ocid1.bootvolume.oc1.test.volume";
    private static final String INSTANCE = "ocid1.instance.oc1.test.instance";
    private final TenantServiceImpl service = new TenantServiceImpl();
    private final OracleInstanceDetailRepository instances = mock(OracleInstanceDetailRepository.class);
    private final Compute compute = mock(Compute.class);
    private final Blockstorage storage = mock(Blockstorage.class);
    private final InstanceDetails instance = new InstanceDetails();
    private final BootVolumeUpdateRequest request = new BootVolumeUpdateRequest();

    @BeforeEach
    void setUp() {
        service.oracleInstanceDetailRepository = instances;
        instance.setId(42L);
        instance.setCloudType(1);
        instance.setTenantId(7L);
        instance.setInstanceId(INSTANCE);
        instance.setBootVolumeId(VOLUME);
        instance.setVpusPerGB("10");
        request.setTenantId("7");
        request.setInstanceDetailId(42L);
        request.setVpusPerGB(20L);
    }

    private void attached(String id) {
        when(compute.getInstance(any())).thenReturn(GetInstanceResponse.builder().instance(
                Instance.builder().id(INSTANCE).compartmentId("child").availabilityDomain("AD1").build()).build());
        ComputePaginators pages = mock(ComputePaginators.class);
        when(compute.getPaginators()).thenReturn(pages);
        when(pages.listBootVolumeAttachmentsRecordIterator(any())).thenReturn(Collections.singletonList(
                BootVolumeAttachment.builder().instanceId(INSTANCE).bootVolumeId(id)
                        .lifecycleState(BootVolumeAttachment.LifecycleState.Attached).build()));
        when(storage.getBootVolume(any())).thenReturn(GetBootVolumeResponse.builder().etag("version-1")
                .bootVolume(BootVolume.builder().id(id).vpusPerGB(10L).build()).build());
    }

    private UpdateBootVolumeResponse updated(String id, long vpus) {
        return UpdateBootVolumeResponse.builder().__httpStatusCode__(200)
                .bootVolume(BootVolume.builder().id(id).vpusPerGB(vpus).build()).build();
    }

    private UpdateBootVolumeResponse change() {
        return service.updateBootVolume(VOLUME, TenantServiceImpl.bootVolumeUpdateDetails(request), instance, compute, storage);
    }

    @Test
    void refusesWrongTenantOrVolumeOrMissingPermissionBeforeCloudAccess() {
        TenantRepository tenants = mock(TenantRepository.class);
        ReflectionTestUtils.setField(service, "tenantRepository", tenants);
        Tenant tenant = new Tenant();
        tenant.setId(7L);
        when(tenants.findById(7L)).thenReturn(Optional.of(tenant));
        when(instances.findById(42L)).thenReturn(Optional.of(instance));
        assertThrows(IllegalArgumentException.class, () -> service.updateBootVolumeVpus("wrong-volume", request));
        instance.setTenantId(8L);
        assertThrows(IllegalArgumentException.class, () -> service.updateBootVolumeVpus(VOLUME, request));
        instance.setTenantId(7L);
        tenant.setPermissionMode(OciPermissions.MODE);
        tenant.setPermissionsJson("[\"BASIC_READ\"]");
        assertThrows(OciPermissionDeniedException.class, () -> service.updateBootVolumeVpus(VOLUME, request));
        verify(instances, never()).save(any());
    }

    @Test
    void preventsChangesAfterTheBootVolumeWasReplaced() {
        attached("different-volume");
        assertThrows(IllegalArgumentException.class, this::change);
        verify(storage, never()).updateBootVolume(any());
        verifyNoInteractions(instances);
    }

    @Test
    void updatesOnlyTheAttachedVolumeAndPersistsConfirmedPerformance() {
        attached(VOLUME);
        when(storage.updateBootVolume(any())).thenReturn(updated(VOLUME, 20));
        change();
        verify(storage).updateBootVolume(argThat((UpdateBootVolumeRequest update) ->
                VOLUME.equals(update.getBootVolumeId()) && "version-1".equals(update.getIfMatch())
                        && Long.valueOf(20).equals(update.getUpdateBootVolumeDetails().getVpusPerGB())));
        verify(instances).save(instance);
        assertEquals("20", instance.getVpusPerGB());
    }

    @Test
    void missingConflictingOrRejectedUpdatesLeaveCachedPerformanceAlone() {
        attached(VOLUME);
        UpdateBootVolumeResponse rejected = UpdateBootVolumeResponse.builder().__httpStatusCode__(403)
                .bootVolume(BootVolume.builder().id(VOLUME).vpusPerGB(20L).build()).build();
        when(storage.updateBootVolume(any())).thenReturn(null, updated("other", 20), updated(VOLUME, 10), rejected)
                .thenThrow(new BmcException(412, "PreconditionFailed", "conflict", "test"));
        for (int i = 0; i < 4; i++) {
            assertThrows(IllegalStateException.class, this::change);
        }
        assertThrows(BmcException.class, this::change);
        assertEquals("10", instance.getVpusPerGB());
        verifyNoInteractions(instances);
    }

    @Test
    void controllerReportsConcurrentChangesWithoutExposingOciDetails() {
        TenantController controller = new TenantController();
        TenantService tenants = mock(TenantService.class);
        ReflectionTestUtils.setField(controller, "tenantService", tenants);
        when(tenants.updateBootVolumeVpus(VOLUME, request))
                .thenThrow(new BmcException(412, "PreconditionFailed", "raw OCI details", "test"));
        ResponseEntity<?> response = controller.updateBootVolumeVpus(VOLUME, request);
        assertEquals(409, response.getStatusCodeValue());
        ApiResponse body = (ApiResponse) response.getBody();
        assertFalse(body.isSuccess());
        assertFalse(body.getMessage().contains("raw OCI details"));
    }

    @Test
    void directVolumeRenameDoesNotRequireAnInstanceOrModifyPerformance() {
        request.setInstanceDetailId(null);
        request.setDisplayName("renamed");
        when(storage.updateBootVolume(any())).thenReturn(updated(VOLUME, 10));
        for (Long omitted : new Long[]{null, -1L}) {
            request.setVpusPerGB(omitted);
            UpdateBootVolumeDetails details = TenantServiceImpl.bootVolumeUpdateDetails(request);
            assertNull(details.getVpusPerGB());
            assertEquals("renamed", details.getDisplayName());
            service.updateBootVolume(VOLUME, details, null, null, storage);
        }
        verify(storage, times(2)).updateBootVolume(any());
        verifyNoInteractions(instances);
    }

    @Test
    void validatesVpusWithoutTreatingZeroAsAnOmittedValue() {
        for (Long invalid : new Long[]{null, -1L, -10L, 11L, 130L}) {
            request.setVpusPerGB(invalid);
            assertThrows(IllegalArgumentException.class, () -> TenantServiceImpl.bootVolumeUpdateDetails(request));
        }
        for (long valid : new long[]{0, 10, 120}) {
            request.setVpusPerGB(valid);
            assertEquals(valid, TenantServiceImpl.bootVolumeUpdateDetails(request).getVpusPerGB().longValue());
        }
    }
}
