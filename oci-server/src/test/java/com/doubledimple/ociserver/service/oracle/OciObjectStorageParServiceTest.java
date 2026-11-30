package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.objectstorage.ObjectStorage;
import com.oracle.bmc.objectstorage.model.Bucket;
import com.oracle.bmc.objectstorage.model.CreatePreauthenticatedRequestDetails;
import com.oracle.bmc.objectstorage.model.PreauthenticatedRequest;
import com.oracle.bmc.objectstorage.model.PreauthenticatedRequestSummary;
import com.oracle.bmc.objectstorage.requests.CreatePreauthenticatedRequestRequest;
import com.oracle.bmc.objectstorage.requests.DeletePreauthenticatedRequestRequest;
import com.oracle.bmc.objectstorage.requests.GetBucketRequest;
import com.oracle.bmc.objectstorage.requests.ListPreauthenticatedRequestsRequest;
import com.oracle.bmc.objectstorage.requests.UpdateBucketRequest;
import com.oracle.bmc.objectstorage.responses.CreatePreauthenticatedRequestResponse;
import com.oracle.bmc.objectstorage.responses.GetBucketResponse;
import com.oracle.bmc.objectstorage.responses.ListPreauthenticatedRequestsResponse;
import com.oracle.bmc.objectstorage.responses.UpdateBucketResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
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

class OciObjectStorageParServiceTest {

    @Test
    void listPreauthenticatedRequestsComputesActiveAndExpiredCounts() {
        TenantRepository repo = mock(TenantRepository.class);
        ObjectStorage client = mock(ObjectStorage.class);
        Tenant tenant = sampleTenant(1L, null, null);
        when(repo.findById(1L)).thenReturn(Optional.of(tenant));

        long now = System.currentTimeMillis();
        PreauthenticatedRequestSummary active = PreauthenticatedRequestSummary.builder()
                .id("par-active")
                .name("download-link")
                .accessType(PreauthenticatedRequestSummary.AccessType.AnyObjectRead)
                .bucketListingAction(PreauthenticatedRequest.BucketListingAction.ListObjects)
                .timeCreated(new Date(now - 3600_000L))
                .timeExpires(new Date(now + 86400_000L))
                .build();
        PreauthenticatedRequestSummary expired = PreauthenticatedRequestSummary.builder()
                .id("par-expired")
                .name("old-link")
                .objectName("backup.tar.gz")
                .accessType(PreauthenticatedRequestSummary.AccessType.ObjectRead)
                .timeCreated(new Date(now - 172800_000L))
                .timeExpires(new Date(now - 3600_000L))
                .build();

        when(client.listPreauthenticatedRequests(any(ListPreauthenticatedRequestsRequest.class)))
                .thenReturn(ListPreauthenticatedRequestsResponse.builder()
                        .items(Arrays.asList(expired, active))
                        .build());

        OciObjectStorageParService service = new OciObjectStorageParService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> result = service.listPreauthenticatedRequests(1L, "ax123", "my-bucket", null);

        assertEquals(2, result.get("totalCount"));
        assertEquals(1, result.get("activeCount"));
        assertEquals(1, result.get("expiredCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");
        assertEquals("par-active", items.get(0).get("id"));
        assertFalse((Boolean) items.get(0).get("expired"));
        assertEquals("par-expired", items.get(1).get("id"));
        assertTrue((Boolean) items.get(1).get("expired"));
    }

    @Test
    void createPreauthenticatedRequestBuildsFullUrlAndValidatesSingleObject() {
        TenantRepository repo = mock(TenantRepository.class);
        ObjectStorage client = mock(ObjectStorage.class);
        Tenant tenant = sampleTenant(2L, null, null);
        when(repo.findById(2L)).thenReturn(Optional.of(tenant));
        when(client.getEndpoint()).thenReturn("https://objectstorage.us-sanjose-1.oraclecloud.com");

        when(client.createPreauthenticatedRequest(any(CreatePreauthenticatedRequestRequest.class)))
                .thenReturn(CreatePreauthenticatedRequestResponse.builder()
                        .preauthenticatedRequest(PreauthenticatedRequest.builder()
                                .id("par-100")
                                .name("ci-upload")
                                .accessType(PreauthenticatedRequest.AccessType.AnyObjectWrite)
                                .bucketListingAction(PreauthenticatedRequest.BucketListingAction.Deny)
                                .accessUri("/p/secret-token/n/ax123/b/backups/o/")
                                .timeCreated(new Date())
                                .timeExpires(new Date(System.currentTimeMillis() + 3600_000L))
                                .build())
                        .build());

        OciObjectStorageParService service = new OciObjectStorageParService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        // Single-object PAR without objectName must be rejected
        assertThrows(IllegalArgumentException.class, () -> service.createPreauthenticatedRequest(
                2L, "ax123", "backups", "bad", "ObjectRead", "", null, 3600L, null));

        Map<String, Object> created = service.createPreauthenticatedRequest(
                2L, "ax123", "backups", "ci-upload", "AnyObjectWrite", "nightly/", "Deny", 3600L, null);

        assertEquals("par-100", created.get("id"));
        assertEquals("https://objectstorage.us-sanjose-1.oraclecloud.com/p/secret-token/n/ax123/b/backups/o/",
                created.get("fullUrl"));

        ArgumentCaptor<CreatePreauthenticatedRequestRequest> captor =
                ArgumentCaptor.forClass(CreatePreauthenticatedRequestRequest.class);
        verify(client).createPreauthenticatedRequest(captor.capture());
        CreatePreauthenticatedRequestDetails sent = captor.getValue().getCreatePreauthenticatedRequestDetails();
        assertEquals(CreatePreauthenticatedRequestDetails.AccessType.AnyObjectWrite, sent.getAccessType());
        assertEquals("nightly/", sent.getObjectName());
    }

    @Test
    void bucketDetailsAndUpdateEnforceManagedPermissions() {
        TenantRepository repo = mock(TenantRepository.class);
        ObjectStorage client = mock(ObjectStorage.class);
        Tenant readOnlyTenant = sampleTenant(3L, "managed-v1", "[\"BASIC_READ\"]");
        when(repo.findById(3L)).thenReturn(Optional.of(readOnlyTenant));

        when(client.getBucket(any(GetBucketRequest.class))).thenReturn(GetBucketResponse.builder()
                .bucket(Bucket.builder()
                        .name("assets")
                        .namespace("ax123")
                        .publicAccessType(Bucket.PublicAccessType.ObjectRead)
                        .storageTier(Bucket.StorageTier.Standard)
                        .versioning(Bucket.Versioning.Enabled)
                        .autoTiering(Bucket.AutoTiering.InfrequentAccess)
                        .approximateCount(42L)
                        .approximateSize(1048576L)
                        .build())
                .build());

        OciObjectStorageParService service = new OciObjectStorageParService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> details = service.getBucketDetails(3L, "ax123", "assets");
        assertEquals("ObjectRead", details.get("publicAccessType"));
        assertEquals(42L, details.get("approximateCount"));
        assertEquals(1048576L, details.get("approximateSize"));

        // Managed tenant lacking VOLUME_MANAGE cannot update bucket or delete PAR
        assertThrows(OciPermissionDeniedException.class,
                () -> service.updateBucket(3L, "ax123", "assets", "NoPublicAccess", null, null));
        assertThrows(OciPermissionDeniedException.class,
                () -> service.deletePreauthenticatedRequest(3L, "ax123", "assets", "par-1"));

        // Unrestricted tenant can update bucket & delete PAR
        Tenant fullTenant = sampleTenant(4L, null, null);
        when(repo.findById(4L)).thenReturn(Optional.of(fullTenant));
        when(client.updateBucket(any(UpdateBucketRequest.class))).thenReturn(UpdateBucketResponse.builder()
                .bucket(Bucket.builder()
                        .name("assets")
                        .namespace("ax123")
                        .publicAccessType(Bucket.PublicAccessType.NoPublicAccess)
                        .build())
                .build());
        Map<String, Object> updated = service.updateBucket(4L, "ax123", "assets", "NoPublicAccess", null, null);
        assertEquals("NoPublicAccess", updated.get("publicAccessType"));

        service.deletePreauthenticatedRequest(4L, "ax123", "assets", "par-1");
        verify(client).deletePreauthenticatedRequest(any(DeletePreauthenticatedRequestRequest.class));
    }

    private static Tenant sampleTenant(Long id, String mode, String permissionsJson) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenantId("ocid1.tenancy.oc1..example");
        tenant.setRegion("us-sanjose-1");
        tenant.setPermissionMode(mode);
        tenant.setPermissionsJson(permissionsJson);
        return tenant;
    }
}
