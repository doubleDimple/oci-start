package com.doubledimple.ociserver.service.oracle.impl;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputePaginators;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.requests.*;
import com.oracle.bmc.core.responses.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;

import static com.oracle.bmc.core.model.BootVolumeAttachment.LifecycleState.Attached;
import static com.oracle.bmc.core.model.BootVolumeAttachment.LifecycleState.Detached;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OracleInstanceExpansionTest {
    private final Compute compute = mock(Compute.class);
    private final Blockstorage storage = mock(Blockstorage.class);
    private final OracleInstanceDetailRepository records = mock(OracleInstanceDetailRepository.class);
    private final OracleInstanceServiceImpl service = new OracleInstanceServiceImpl();
    private final InstanceDetails record = new InstanceDetails();

    @BeforeEach
    void prepare() {
        ReflectionTestUtils.setField(service, "oracleInstanceDetailRepository", records);
        record.setInstanceId("instance");
        record.setCompartmentId("previous-compartment");
        record.setBootVolumeId("boot");
        record.setBootVolumeSizeInGBs(47L);
        when(compute.getPaginators()).thenReturn(new ComputePaginators(compute));
        when(compute.getInstance(any())).thenReturn(GetInstanceResponse.builder()
                .instance(Instance.builder().id("instance").availabilityDomain("AD-1")
                        .compartmentId("child-compartment").build()).build());
        when(storage.getBootVolume(any())).thenReturn(GetBootVolumeResponse.builder()
                .bootVolume(volume(47L)).etag("version-1").build());
    }

    private BootVolume volume(long size) {
        return BootVolume.builder().id("boot").sizeInGBs(size).build();
    }

    private BootVolumeAttachment attached(String instance, String id) {
        return BootVolumeAttachment.builder().instanceId(instance).bootVolumeId(id).lifecycleState(Attached).build();
    }

    private void attachments(BootVolumeAttachment... items) {
        when(compute.listBootVolumeAttachments(any())).thenReturn(
                ListBootVolumeAttachmentsResponse.builder().items(Arrays.asList(items)).build());
    }

    @Test
    void resizesOnlyTheCurrentlyAttachedVolumeInTheLiveInstanceCompartment() {
        BootVolumeAttachment old = BootVolumeAttachment.builder().instanceId("instance")
                .bootVolumeId("old-boot").lifecycleState(Detached).build();
        when(compute.listBootVolumeAttachments(any())).thenReturn(
                ListBootVolumeAttachmentsResponse.builder().items(Collections.singletonList(old)).opcNextPage("next").build(),
                ListBootVolumeAttachmentsResponse.builder().items(Collections.singletonList(attached("instance", "boot"))).build());
        when(storage.updateBootVolume(any())).thenReturn(UpdateBootVolumeResponse.builder()
                .__httpStatusCode__(200).bootVolume(volume(80L)).build());

        assertTrue(service.expandBootVolume(record, 80L, compute, storage).isSuccess());

        ArgumentCaptor<ListBootVolumeAttachmentsRequest> query = ArgumentCaptor.forClass(ListBootVolumeAttachmentsRequest.class);
        verify(compute, times(2)).listBootVolumeAttachments(query.capture());
        assertEquals("next", query.getValue().getPage());
        for (ListBootVolumeAttachmentsRequest request : query.getAllValues()) {
            assertEquals("child-compartment", request.getCompartmentId());
            assertEquals("AD-1", request.getAvailabilityDomain());
            assertEquals("instance", request.getInstanceId());
        }
        verify(storage).getBootVolume(argThat(r -> "boot".equals(r.getBootVolumeId())));
        ArgumentCaptor<UpdateBootVolumeRequest> update = ArgumentCaptor.forClass(UpdateBootVolumeRequest.class);
        verify(storage).updateBootVolume(update.capture());
        assertEquals("boot", update.getValue().getBootVolumeId());
        assertEquals("version-1", update.getValue().getIfMatch());
        assertEquals(80L, update.getValue().getUpdateBootVolumeDetails().getSizeInGBs().longValue());
        assertEquals(80L, record.getBootVolumeSizeInGBs().longValue());
        verify(records).saveAndFlush(record);
    }

    @Test
    void neverFallsBackToLocalVolumeWhenAttachmentCannotBeVerified() {
        attachments();
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        attachments(attached("different-instance", "boot"));
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        attachments(attached("instance", "boot"), attached("instance", "other"));
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        verifyNoInteractions(storage, records);
    }

    @Test
    void refusesAChangedVolumeOrSizeBasedOnStaleLocalData() {
        attachments(attached("instance", "boot"));
        record.setBootVolumeId("stale-boot");
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        record.setBootVolumeId("boot");
        when(storage.getBootVolume(any())).thenReturn(GetBootVolumeResponse.builder().bootVolume(volume(80L)).build());
        ApiResponse result = service.expandBootVolume(record, 60L, compute, storage);
        assertFalse(result.isSuccess());
        assertTrue(result.getMessage().contains("80 GB"));
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        verify(storage, never()).updateBootVolume(any());
        verifyNoInteractions(records);
    }

    @Test
    void unconfirmedWriteDoesNotChangeLocalSize() {
        attachments(attached("instance", "boot"));
        when(storage.updateBootVolume(any())).thenReturn(
                UpdateBootVolumeResponse.builder().__httpStatusCode__(200).bootVolume(volume(47L)).build(),
                UpdateBootVolumeResponse.builder().__httpStatusCode__(409).bootVolume(volume(80L)).build(),
                UpdateBootVolumeResponse.builder().__httpStatusCode__(200).build());
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        assertFalse(service.expandBootVolume(record, 80L, compute, storage).isSuccess());
        assertEquals(47L, record.getBootVolumeSizeInGBs().longValue());
        verifyNoInteractions(records);
    }
}
