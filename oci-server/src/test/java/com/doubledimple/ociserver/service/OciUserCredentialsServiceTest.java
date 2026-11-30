package com.doubledimple.ociserver.service;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.model.AuthToken;
import com.oracle.bmc.identity.model.CustomerSecretKey;
import com.oracle.bmc.identity.model.CustomerSecretKeySummary;
import com.oracle.bmc.identity.model.Policy;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.model.User;
import com.oracle.bmc.identity.model.UserCapabilities;
import com.oracle.bmc.identity.requests.CreateAuthTokenRequest;
import com.oracle.bmc.identity.requests.CreateCustomerSecretKeyRequest;
import com.oracle.bmc.identity.requests.DeleteAuthTokenRequest;
import com.oracle.bmc.identity.requests.DeleteCustomerSecretKeyRequest;
import com.oracle.bmc.identity.requests.GetUserRequest;
import com.oracle.bmc.identity.requests.ListAuthTokensRequest;
import com.oracle.bmc.identity.requests.ListCompartmentsRequest;
import com.oracle.bmc.identity.requests.ListCustomerSecretKeysRequest;
import com.oracle.bmc.identity.requests.ListPoliciesRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.identity.requests.UpdateUserCapabilitiesRequest;
import com.oracle.bmc.identity.responses.CreateAuthTokenResponse;
import com.oracle.bmc.identity.responses.CreateCustomerSecretKeyResponse;
import com.oracle.bmc.identity.responses.GetUserResponse;
import com.oracle.bmc.identity.responses.ListAuthTokensResponse;
import com.oracle.bmc.identity.responses.ListCompartmentsResponse;
import com.oracle.bmc.identity.responses.ListCustomerSecretKeysResponse;
import com.oracle.bmc.identity.responses.ListPoliciesResponse;
import com.oracle.bmc.identity.responses.ListRegionSubscriptionsResponse;
import com.oracle.bmc.identity.responses.UpdateUserCapabilitiesResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OciUserCredentialsServiceTest {

    private static final String TENANCY_OCID = "ocid1.tenancy.oc1..aaaaaaaatenancy";
    private static final String PANEL_USER_OCID = "ocid1.user.oc1..aaaaaaaapaneluser";
    private static final String OTHER_USER_OCID = "ocid1.user.oc1..aaaaaaaotheruser";

    private TenantRepository tenantRepository;
    private Identity identityClient;
    private OciUserCredentialsService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        identityClient = mock(Identity.class);
        service = new OciUserCredentialsService(tenantRepository, t -> identityClient, t -> "nrsample123");

        when(identityClient.listRegionSubscriptions(any(ListRegionSubscriptionsRequest.class)))
                .thenReturn(ListRegionSubscriptionsResponse.builder()
                        .items(Collections.singletonList(RegionSubscription.builder()
                                .regionName("us-phoenix-1")
                                .isHomeRegion(true)
                                .build()))
                        .build());
    }

    private Tenant buildTenant(boolean managed) {
        Tenant tenant = new Tenant();
        tenant.setId(42L);
        tenant.setCloudType(1);
        tenant.setTenancy(TENANCY_OCID);
        tenant.setTenantId(PANEL_USER_OCID);
        tenant.setRegion("us-phoenix-1");
        if (managed) {
            tenant.setPermissionMode(OciPermissions.MODE);
            tenant.setPermissionsJson("[\"BASIC_READ\",\"USER_READ\"]");
        }
        return tenant;
    }

    @Test
    @SuppressWarnings("unchecked")
    void createCustomerSecretKey_returnsOneTimeSecretAndRcloneSnippet() {
        Tenant tenant = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.listCustomerSecretKeys(any(ListCustomerSecretKeysRequest.class)))
                .thenReturn(ListCustomerSecretKeysResponse.builder().items(Collections.emptyList()).build());
        when(identityClient.createCustomerSecretKey(any(CreateCustomerSecretKeyRequest.class)))
                .thenReturn(CreateCustomerSecretKeyResponse.builder()
                        .customerSecretKey(CustomerSecretKey.builder()
                                .id("ak-1234567890")
                                .key("sk-super-secret-value")
                                .displayName("rclone-backup")
                                .lifecycleState(CustomerSecretKey.LifecycleState.Active)
                                .timeCreated(new Date())
                                .build())
                        .build());

        ApiResponse resp = service.createCustomerSecretKey("42", OTHER_USER_OCID, "rclone-backup");
        assertTrue(resp.isSuccess());
        Map<String, Object> data = (Map<String, Object>) resp.getData();
        assertEquals("ak-1234567890", data.get("accessKeyId"));
        assertEquals("sk-super-secret-value", data.get("secretKey"));
        assertEquals("https://nrsample123.compat.objectstorage.us-phoenix-1.oraclecloud.com", data.get("s3Endpoint"));
        assertTrue(String.valueOf(data.get("rcloneConfigSnippet")).contains("access_key_id = ak-1234567890"));
        verify(identityClient).setRegion("us-phoenix-1");
    }

    @Test
    void createCustomerSecretKey_enforcesTwoKeyLimit() {
        Tenant tenant = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.listCustomerSecretKeys(any(ListCustomerSecretKeysRequest.class)))
                .thenReturn(ListCustomerSecretKeysResponse.builder()
                        .items(Arrays.asList(
                                CustomerSecretKeySummary.builder().id("k1").displayName("k1").build(),
                                CustomerSecretKeySummary.builder().id("k2").displayName("k2").build()
                        )).build());

        ApiResponse resp = service.createCustomerSecretKey("42", OTHER_USER_OCID, "k3");
        assertFalse(resp.isSuccess());
        assertTrue(resp.getMessage().contains("最多 2 个"));
        verify(identityClient, never()).createCustomerSecretKey(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createAuthToken_returnsOneTimeTokenAndOcirHost() {
        Tenant tenant = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.listAuthTokens(any(ListAuthTokensRequest.class)))
                .thenReturn(ListAuthTokensResponse.builder().items(Collections.emptyList()).build());
        when(identityClient.createAuthToken(any(CreateAuthTokenRequest.class)))
                .thenReturn(CreateAuthTokenResponse.builder()
                        .authToken(AuthToken.builder()
                                .id("ocid1.authtoken.oc1..tok1")
                                .description("docker-ocir")
                                .token("one-time-token-xyz")
                                .lifecycleState(AuthToken.LifecycleState.Active)
                                .timeCreated(new Date())
                                .build())
                        .build());

        ApiResponse resp = service.createAuthToken("42", OTHER_USER_OCID, "docker-ocir");
        assertTrue(resp.isSuccess());
        Map<String, Object> data = (Map<String, Object>) resp.getData();
        assertEquals("one-time-token-xyz", data.get("token"));
        assertEquals("us-phoenix-1.ocir.io", data.get("ocirHost"));
    }

    @Test
    void updateUserCapabilities_blocksDisablingApiKeysOnCurrentPanelUser() {
        Tenant tenant = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));

        ApiResponse resp = service.updateUserCapabilities("42", PANEL_USER_OCID, true, false, true, true, false);
        assertFalse(resp.isSuccess());
        assertTrue(resp.getMessage().contains("禁止关闭当前面板"));
        verify(identityClient, never()).updateUserCapabilities(any());
    }

    @Test
    void updateUserCapabilities_updatesOtherUserAndBlocksManagedTenant() {
        Tenant normal = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(normal));
        when(identityClient.updateUserCapabilities(any(UpdateUserCapabilitiesRequest.class)))
                .thenReturn(UpdateUserCapabilitiesResponse.builder()
                        .user(User.builder()
                                .id(OTHER_USER_OCID)
                                .capabilities(UserCapabilities.builder()
                                        .canUseConsolePassword(false)
                                        .canUseApiKeys(true)
                                        .canUseAuthTokens(true)
                                        .canUseCustomerSecretKeys(true)
                                        .canUseSmtpCredentials(false)
                                        .build())
                                .build())
                        .build());

        ApiResponse ok = service.updateUserCapabilities("42", OTHER_USER_OCID, false, true, true, true, false);
        assertTrue(ok.isSuccess());
        ArgumentCaptor<UpdateUserCapabilitiesRequest> captor = ArgumentCaptor.forClass(UpdateUserCapabilitiesRequest.class);
        verify(identityClient).updateUserCapabilities(captor.capture());
        assertEquals(Boolean.FALSE, captor.getValue().getUpdateUserCapabilitiesDetails().getCanUseConsolePassword());

        Tenant managed = buildTenant(true);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(managed));
        assertThrows(OciPermissionDeniedException.class,
                () -> service.deleteCustomerSecretKey("42", OTHER_USER_OCID, "ak-1"));
        assertThrows(OciPermissionDeniedException.class,
                () -> service.deleteAuthToken("42", OTHER_USER_OCID, "tok-1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPoliciesAudit_classifiesHighAndLowRiskStatementsAndSortsHighFirst() {
        Tenant tenant = buildTenant(false);
        when(tenantRepository.findById(42L)).thenReturn(Optional.of(tenant));
        when(identityClient.listCompartments(any(ListCompartmentsRequest.class)))
                .thenReturn(ListCompartmentsResponse.builder().items(Collections.emptyList()).build());
        when(identityClient.listPolicies(any(ListPoliciesRequest.class)))
                .thenReturn(ListPoliciesResponse.builder()
                        .items(Arrays.asList(
                                Policy.builder()
                                        .id("ocid1.policy.oc1..low")
                                        .compartmentId(TENANCY_OCID)
                                        .name("readonly-policy")
                                        .statements(Collections.singletonList("Allow group auditors to read all-resources in tenancy"))
                                        .lifecycleState(Policy.LifecycleState.Active)
                                        .build(),
                                Policy.builder()
                                        .id("ocid1.policy.oc1..high")
                                        .compartmentId(TENANCY_OCID)
                                        .name("Tenant Admin Policy")
                                        .statements(Arrays.asList(
                                                "Allow group Administrators to manage all-resources in tenancy",
                                                "Allow group Ops to manage instances in tenancy"
                                        ))
                                        .lifecycleState(Policy.LifecycleState.Active)
                                        .build()
                        )).build());

        ApiResponse resp = service.listPoliciesAudit("42");
        assertTrue(resp.isSuccess());
        Map<String, Object> data = (Map<String, Object>) resp.getData();
        assertEquals(2, data.get("totalPolicies"));
        assertEquals(1, data.get("highRiskCount"));
        assertEquals(1, data.get("mediumRiskCount"));
        List<Map<String, Object>> policies = (List<Map<String, Object>>) data.get("policies");
        assertEquals("Tenant Admin Policy", policies.get(0).get("name"));
        assertEquals("HIGH", policies.get(0).get("risk"));
        assertEquals("readonly-policy", policies.get(1).get("name"));
        assertEquals("LOW", policies.get(1).get("risk"));
    }
}
