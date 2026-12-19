package com.doubledimple.ociserver.service.impl;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.entity.TenantEmailConfig;
import com.doubledimple.dao.repository.CloudTenancyRepository;
import com.doubledimple.dao.repository.TenantEmailConfigRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.pojo.request.CloudflareConfig;
import com.doubledimple.ociserver.service.EmailService;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.third.dns.CloudflareService;
import com.doubledimple.ociserver.utils.oracle.OciEmailUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantEmailActivationTest {
    private static final String DOMAIN = "example.com";
    private final Tenant tenant = new Tenant();
    private final TenantServiceImpl service = new TenantServiceImpl();
    private final EmailServiceImpl email = new EmailServiceImpl();
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final TenantEmailConfigRepository configs = mock(TenantEmailConfigRepository.class);
    private final CloudflareConfig provider = new CloudflareConfig();
    private final Map<String, Object> request = new HashMap<>();

    @BeforeEach
    void prepare() {
        tenant.setId(42L);
        tenant.setRegion("ap-tokyo-1");
        request.put("tenantId", "42");
        request.put("emailDomain", DOMAIN);
        when(tenants.findById(42L)).thenReturn(Optional.of(tenant));
        ReflectionTestUtils.setField(service, "tenantRepository", tenants);
        service.cloudTenancyRepository = mock(CloudTenancyRepository.class);
        service.emailService = email;
        email.tenantRepository = tenants;
        email.tenantEmailConfigRepository = configs;
        email.systemConfigService = mock(SystemConfigService.class);
        email.ociEmailUtils = mock(OciEmailUtils.class);
        email.cloudflareService = mock(CloudflareService.class);
        provider.setEnabled(true);
        provider.setEmail("admin@example.com");
        provider.setApiToken("test-key");
        when(email.systemConfigService.getCloudflareConfig()).thenReturn(provider);
    }

    @Test
    void rejectsMissingDisabledAndIncompleteCloudflareBeforeAnyCloudWork() {
        CloudflareConfig incomplete = new CloudflareConfig();
        incomplete.setEnabled(true);
        provider.setEnabled(false);
        when(email.systemConfigService.getCloudflareConfig()).thenReturn(null, provider, incomplete);
        for (int i = 0; i < 3; i++) {
            ApiResponse response = service.enableEmailService(request);
            assertFalse(response.isSuccess());
            assertTrue(response.getMessage().contains("启用 Cloudflare"));
        }
        assertEquals(0, tenant.getEmailEnable());
        verify(tenants, never()).save(any());
        verifyNoInteractions(configs, email.ociEmailUtils, email.cloudflareService);
    }

    @Test
    void nullResultIsFailure() {
        service.emailService = mock(EmailService.class);
        assertFalse(service.enableEmailService(request).isSuccess());
        assertEquals(0, tenant.getEmailEnable());
        verify(tenants, never()).save(any());
    }

    @Test
    void propagatesOciFailureAndPreservesPreviouslyEnabledConfiguration() {
        tenant.setEmailEnable(1);
        TenantEmailConfig existing = new TenantEmailConfig();
        existing.setTenantId(42L);
        when(configs.findByDomainName(DOMAIN)).thenReturn(Optional.of(existing));
        ApiResponse failure = ApiResponse.error("创建域名失败");
        when(email.ociEmailUtils.createEmailDomain(tenant, DOMAIN)).thenReturn(failure);
        assertSame(failure, service.enableEmailService(request));
        assertEquals(1, tenant.getEmailEnable());
        verify(configs, never()).delete(any());
        verify(tenants, never()).save(any());
    }

    private void prepareDomain() {
        OciEmailUtils.EmailDomainResult domain = new OciEmailUtils.EmailDomainResult();
        domain.setDomainId("domain-id");
        when(email.ociEmailUtils.createEmailDomain(tenant, DOMAIN)).thenReturn(ApiResponse.success(domain));
        when(email.ociEmailUtils.createSender(tenant, "noreply@" + DOMAIN))
                .thenReturn(ApiResponse.success(new OciEmailUtils.SenderCreationResult()));
        when(email.ociEmailUtils.createDkim(tenant, "domain-id"))
                .thenReturn(ApiResponse.success(new OciEmailUtils.DkimResult()));
    }

    @Test
    void failedDnsWriteStopsBeforeCreatingCredentialsOrSavingAnActiveConfig() {
        prepareDomain();
        CloudflareService dns = spy(new CloudflareService());
        email.cloudflareService = dns;
        doReturn("zone").when(dns).getZoneIdByDomain(DOMAIN);
        doReturn(Collections.emptyList()).when(dns).listDnsRecords("zone");
        doThrow(new IllegalStateException("DNS write failed")).when(dns)
                .createDnsRecord(eq("zone"), eq("TXT"), eq(DOMAIN), anyString(), eq(600), eq(false));
        ApiResponse response = service.enableEmailService(request);
        assertFalse(response.isSuccess());
        assertTrue(response.getMessage().contains("DNS"));
        verify(email.ociEmailUtils, never()).generateSmtpCredentialsForCurrentUser(any(), anyString());
        verify(configs, never()).save(any());
        verify(tenants, never()).save(any());
        assertEquals(0, tenant.getEmailEnable());
    }

    @Test
    void successfulSetupEnablesTenantAndStoresDnsRecordIds() {
        prepareDomain();
        when(email.cloudflareService.addOracleEmailDnsRecords(eq(DOMAIN), any()))
                .thenReturn(ApiResponse.success(Collections.singletonMap("addedRecords", Collections.singletonList("record"))));
        when(email.ociEmailUtils.generateSmtpCredentialsForCurrentUser(eq(tenant), anyString()))
                .thenReturn(ApiResponse.success(new OciEmailUtils.SmtpCredentialsResult()));
        assertTrue(service.enableEmailService(request).isSuccess());
        assertEquals(1, tenant.getEmailEnable());
        verify(configs).save(argThat(config -> config.getActive() && "record".equals(config.getDbsRecordIdsStr())));
        verify(tenants).save(tenant);
    }
}
