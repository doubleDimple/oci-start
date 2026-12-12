package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.email.Email;
import com.oracle.bmc.email.model.Configuration;
import com.oracle.bmc.email.model.Sender;
import com.oracle.bmc.email.model.SenderSummary;
import com.oracle.bmc.email.requests.GetEmailConfigurationRequest;
import com.oracle.bmc.email.requests.ListSendersRequest;
import com.oracle.bmc.email.responses.GetEmailConfigurationResponse;
import com.oracle.bmc.email.responses.ListSendersResponse;
import com.oracle.bmc.emaildataplane.EmailDP;
import com.oracle.bmc.emaildataplane.model.EmailAddress;
import com.oracle.bmc.emaildataplane.model.EmailSubmittedResponse;
import com.oracle.bmc.emaildataplane.requests.SubmitEmailRequest;
import com.oracle.bmc.emaildataplane.responses.SubmitEmailResponse;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciEmailHttpServiceTest {

    private TenantRepository tenantRepository;
    private Email emailCpClient;
    private EmailDP emailDpClient;
    private OciEmailHttpService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        emailCpClient = mock(Email.class);
        emailDpClient = mock(EmailDP.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        Tenant tenant = new Tenant();
        tenant.setId(41L);
        tenant.setUserName("sg-prod");
        tenant.setRegion("ap-singapore-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");

        when(tenantRepository.findById(41L)).thenReturn(Optional.of(tenant));
        service = new OciEmailHttpService(
                tenantRepository,
                t -> provider,
                p -> emailCpClient,
                p -> emailDpClient
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void listApprovedSendersReturnsActiveSendersAndHttpEndpoint() {
        SenderSummary s1 = SenderSummary.builder()
                .id("ocid1.emailsender.oc1..s1")
                .emailAddress("noreply@example.com")
                .lifecycleState(Sender.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        SenderSummary sDeleted = SenderSummary.builder()
                .id("ocid1.emailsender.oc1..s2")
                .emailAddress("old@example.com")
                .lifecycleState(Sender.LifecycleState.Deleted)
                .build();

        when(emailCpClient.listSenders(any(ListSendersRequest.class))).thenReturn(
                ListSendersResponse.builder().items(Arrays.asList(s1, sDeleted)).build()
        );
        when(emailCpClient.getEmailConfiguration(any(GetEmailConfigurationRequest.class))).thenReturn(
                GetEmailConfigurationResponse.builder()
                        .configuration(Configuration.builder()
                                .httpSubmitEndpoint("cell1.submit.email.ap-singapore-1.oci.oraclecloud.com")
                                .smtpSubmitEndpoint("smtp.email.ap-singapore-1.oci.oraclecloud.com")
                                .build())
                        .build()
        );

        Map<String, Object> result = service.listApprovedSenders(41L);
        assertEquals(1, result.get("totalSenders"));
        assertEquals(1, result.get("activeSenders"));
        assertEquals("https://cell1.submit.email.ap-singapore-1.oci.oraclecloud.com",
                result.get("httpSubmitEndpoint"));
        List<Map<String, Object>> senders = (List<Map<String, Object>>) result.get("senders");
        assertEquals("noreply@example.com", senders.get(0).get("emailAddress"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitEmailUsesResolvedCellEndpointAndReturnsReceipt() {
        when(emailCpClient.getEmailConfiguration(any(GetEmailConfigurationRequest.class))).thenReturn(
                GetEmailConfigurationResponse.builder()
                        .configuration(Configuration.builder()
                                .httpSubmitEndpoint("cell2.submit.email.ap-singapore-1.oci.oraclecloud.com")
                                .build())
                        .build()
        );
        when(emailDpClient.submitEmail(any(SubmitEmailRequest.class))).thenReturn(
                SubmitEmailResponse.builder()
                        .opcRequestId("req-123")
                        .emailSubmittedResponse(EmailSubmittedResponse.builder()
                                .messageId("<msg-001@example.com>")
                                .envelopeId("env-001")
                                .suppressedRecipients(Collections.singletonList(
                                        EmailAddress.builder().email("bounced@example.com").build()))
                                .build())
                        .build()
        );

        Map<String, Object> receipt = service.submitEmail(
                41L,
                "noreply@example.com",
                "OCI Ops",
                Collections.singletonList("ops@example.com, bounced@example.com"),
                Collections.<String>emptyList(),
                Collections.<String>emptyList(),
                "Health Check Alert",
                "All systems normal",
                null,
                "support@example.com"
        );

        verify(emailDpClient).setEndpoint("https://cell2.submit.email.ap-singapore-1.oci.oraclecloud.com");
        ArgumentCaptor<SubmitEmailRequest> captor = ArgumentCaptor.forClass(SubmitEmailRequest.class);
        verify(emailDpClient).submitEmail(captor.capture());
        assertEquals(2, captor.getValue().getSubmitEmailDetails().getRecipients().getTo().size());
        assertEquals("OCI Ops", captor.getValue().getSubmitEmailDetails().getSender().getSenderAddress().getName());

        assertEquals("<msg-001@example.com>", receipt.get("messageId"));
        assertEquals("env-001", receipt.get("envelopeId"));
        List<String> suppressed = (List<String>) receipt.get("suppressedRecipients");
        assertEquals(1, suppressed.size());
        assertEquals("bounced@example.com", suppressed.get(0));
    }

    @Test
    void submitEmailValidatesAddressesAndBody() {
        assertThrows(IllegalArgumentException.class, () ->
                service.submitEmail(41L, "not-an-email", null,
                        Collections.singletonList("ops@example.com"), null, null,
                        "Subj", "Body", null, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.submitEmail(41L, "noreply@example.com", null,
                        Collections.<String>emptyList(), null, null,
                        "Subj", "Body", null, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.submitEmail(41L, "noreply@example.com", null,
                        Collections.singletonList("ops@example.com"), null, null,
                        "Subj", "   ", "", null));
    }
}
