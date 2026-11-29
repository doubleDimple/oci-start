package com.doubledimple.ociserver.service;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.pojo.request.DeleteOciUserApiKeyRequest;
import com.doubledimple.ociserver.pojo.response.OciUserApiKeyResp;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.model.ApiKey;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.DeleteApiKeyRequest;
import com.oracle.bmc.identity.requests.ListApiKeysRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.identity.responses.DeleteApiKeyResponse;
import com.oracle.bmc.identity.responses.ListApiKeysResponse;
import com.oracle.bmc.identity.responses.ListRegionSubscriptionsResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OciUserApiKeyServiceTest {

    private static final String TENANCY_OCID = "ocid1.tenancy.oc1..aaaaaaaatenancy";
    private static final String PANEL_USER_OCID = "ocid1.user.oc1..aaaaaaaapaneluser";
    private static final String OTHER_USER_OCID = "ocid1.user.oc1..aaaaaaaotheruser";
    private static final String PANEL_FP = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99";
    private static final String EXTRA_FP = "11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff:00";

    private TenantRepository tenantRepository;
    private Identity identityClient;
    private OciUserApiKeyService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        identityClient = mock(Identity.class);
        service = new OciUserApiKeyService(tenantRepository, t -> identityClient);

        RegionSubscription homeRegion = RegionSubscription.builder()
                .regionName("us-phoenix-1")
                .isHomeRegion(true)
                .build();
        when(identityClient.listRegionSubscriptions(any(ListRegionSubscriptionsRequest.class)))
                .thenReturn(ListRegionSubscriptionsResponse.builder()
                        .items(Collections.singletonList(homeRegion))
                        .build());
    }

    private Tenant createTenant(boolean managed, String permissionsJson) {
        Tenant tenant = new Tenant();
        tenant.setId(42L);
        tenant.setTenancy(TENANCY_OCID);
        tenant.setTenantId(PANEL_USER_OCID);
        tenant.setFingerprint(PANEL_FP.toUpperCase());
        tenant.setRegion("us-sanjose-1");
        if (managed) {
            tenant.setPermissionMode(OciPermissions.MODE);
            tenant.setPermissionsJson(permissionsJson);
        }
        return tenant;
    }

    @Test
    void listUserApiKeysMarksCurrentPanelKeyAndSortsItFirst() throws Exception {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        Date older = new Date(1_700_000_000_000L);
        Date newer = new Date(1_750_000_000_000L);
        ApiKey extraKey = ApiKey.builder()
                .keyId(TENANCY_OCID + "/" + PANEL_USER_OCID + "/" + EXTRA_FP)
                .fingerprint(EXTRA_FP)
                .lifecycleState(ApiKey.LifecycleState.Active)
                .timeCreated(newer)
                .build();
        ApiKey panelKey = ApiKey.builder()
                .keyId(TENANCY_OCID + "/" + PANEL_USER_OCID + "/" + PANEL_FP)
                .fingerprint(PANEL_FP)
                .lifecycleState(ApiKey.LifecycleState.Active)
                .timeCreated(older)
                .build();

        when(identityClient.listApiKeys(any(ListApiKeysRequest.class)))
                .thenReturn(ListApiKeysResponse.builder()
                        .items(Arrays.asList(extraKey, panelKey))
                        .build());

        ApiResponse response = service.listUserApiKeys("42", PANEL_USER_OCID);

        assertTrue(response.isSuccess());
        OciUserApiKeyResp data = (OciUserApiKeyResp) response.getData();
        assertNotNull(data);
        assertTrue(data.isCurrentPanelUser());
        assertTrue(data.isCanDelete());
        assertEquals(PANEL_FP, data.getCurrentPanelFingerprint());
        assertEquals(2, data.getTotalCount());

        // Current panel key must be sorted first and protected from deletion
        OciUserApiKeyResp.ApiKeyItem first = data.getKeys().get(0);
        assertEquals(PANEL_FP, first.getFingerprint());
        assertTrue(first.isCurrentInUse());
        assertFalse(first.isDeletable());

        // Unrecognized / extra key is deletable
        OciUserApiKeyResp.ApiKeyItem second = data.getKeys().get(1);
        assertEquals(EXTRA_FP, second.getFingerprint());
        assertFalse(second.isCurrentInUse());
        assertTrue(second.isDeletable());

        verify(identityClient).setRegion("us-phoenix-1");
        verify(identityClient).close();
    }

    @Test
    void listUserApiKeysForOtherUserDoesNotMarkCurrentInUse() {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        ApiKey key = ApiKey.builder()
                .keyId(TENANCY_OCID + "/" + OTHER_USER_OCID + "/" + PANEL_FP)
                .fingerprint(PANEL_FP)
                .lifecycleState(ApiKey.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        when(identityClient.listApiKeys(any(ListApiKeysRequest.class)))
                .thenReturn(ListApiKeysResponse.builder().items(Collections.singletonList(key)).build());

        ApiResponse response = service.listUserApiKeys("42", OTHER_USER_OCID);

        assertTrue(response.isSuccess());
        OciUserApiKeyResp data = (OciUserApiKeyResp) response.getData();
        assertFalse(data.isCurrentPanelUser());
        assertNull(data.getCurrentPanelFingerprint());
        assertFalse(data.getKeys().get(0).isCurrentInUse());
        assertTrue(data.getKeys().get(0).isDeletable());
    }

    @Test
    void deleteUserApiKeyRejectsActivePanelKeyBeforeCallingOci() {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        DeleteOciUserApiKeyRequest request = new DeleteOciUserApiKeyRequest();
        request.setTenantId("42");
        request.setUserId(PANEL_USER_OCID);
        request.setFingerprint(PANEL_FP);

        ApiResponse response = service.deleteUserApiKey(request);

        assertFalse(response.isSuccess());
        assertTrue(response.getMessage().contains("不能删除当前面板正在使用的 API 密钥"));
        verifyNoInteractions(identityClient);
    }

    @Test
    void deleteUserApiKeyDeletesNonCurrentKeyInHomeRegion() throws Exception {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.deleteApiKey(any(DeleteApiKeyRequest.class)))
                .thenReturn(DeleteApiKeyResponse.builder().build());

        DeleteOciUserApiKeyRequest request = new DeleteOciUserApiKeyRequest();
        request.setTenantId("42");
        request.setUserId(PANEL_USER_OCID);
        request.setFingerprint(EXTRA_FP.toUpperCase());

        ApiResponse response = service.deleteUserApiKey(request);

        assertTrue(response.isSuccess());
        verify(identityClient).setRegion("us-phoenix-1");
        ArgumentCaptor<DeleteApiKeyRequest> captor = ArgumentCaptor.forClass(DeleteApiKeyRequest.class);
        verify(identityClient).deleteApiKey(captor.capture());
        assertEquals(PANEL_USER_OCID, captor.getValue().getUserId());
        assertEquals(EXTRA_FP, captor.getValue().getFingerprint());
        verify(identityClient).close();
    }

    @Test
    void managedTenantCanReadWhenPermittedButCannotDeleteApiKeys() {
        Tenant tenant = createTenant(true, "[\"BASIC_READ\",\"USER_READ\"]");
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        ApiKey key = ApiKey.builder()
                .keyId("k1")
                .fingerprint(EXTRA_FP)
                .lifecycleState(ApiKey.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        when(identityClient.listApiKeys(any(ListApiKeysRequest.class)))
                .thenReturn(ListApiKeysResponse.builder().items(Collections.singletonList(key)).build());

        ApiResponse listResp = service.listUserApiKeys("42", PANEL_USER_OCID);
        assertTrue(listResp.isSuccess());
        OciUserApiKeyResp data = (OciUserApiKeyResp) listResp.getData();
        assertFalse(data.isCanDelete());
        assertFalse(data.getKeys().get(0).isDeletable());

        DeleteOciUserApiKeyRequest deleteReq = new DeleteOciUserApiKeyRequest();
        deleteReq.setTenantId("42");
        deleteReq.setUserId(PANEL_USER_OCID);
        deleteReq.setFingerprint(EXTRA_FP);

        assertThrows(OciPermissionDeniedException.class, () -> service.deleteUserApiKey(deleteReq));
        verify(identityClient, never()).deleteApiKey(any());
    }

    @Test
    void managedTenantWithoutUserReadCannotListApiKeys() {
        Tenant tenant = createTenant(true, "[\"BASIC_READ\"]");
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        assertThrows(OciPermissionDeniedException.class, () -> service.listUserApiKeys("42", PANEL_USER_OCID));
        verifyNoInteractions(identityClient);
    }

    @Test
    void rejectsInvalidUserOcidAndFingerprint() {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        ApiResponse badUser = service.listUserApiKeys("42", "not-a-user-ocid");
        assertFalse(badUser.isSuccess());

        DeleteOciUserApiKeyRequest badFp = new DeleteOciUserApiKeyRequest();
        badFp.setTenantId("42");
        badFp.setUserId(PANEL_USER_OCID);
        badFp.setFingerprint("invalid-fp");
        ApiResponse badFpResp = service.deleteUserApiKey(badFp);
        assertFalse(badFpResp.isSuccess());

        verifyNoInteractions(identityClient);
    }

    @Test
    void mapsBmc403ToActionableChineseMessage() {
        Tenant tenant = createTenant(false, null);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.listApiKeys(any(ListApiKeysRequest.class)))
                .thenThrow(new BmcException(403, "NotAuthorizedOrNotFound", "Authorization failed", "req-1"));

        ApiResponse response = service.listUserApiKeys("42", PANEL_USER_OCID);

        assertFalse(response.isSuccess());
        assertTrue(response.getMessage().contains("403"));
    }
}
