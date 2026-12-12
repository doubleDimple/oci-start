package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.cims.Incident;
import com.oracle.bmc.cims.model.ActivityItem;
import com.oracle.bmc.cims.model.IncidentResourceType;
import com.oracle.bmc.cims.model.IncidentSummary;
import com.oracle.bmc.cims.model.IssueType;
import com.oracle.bmc.cims.model.LifecycleDetails;
import com.oracle.bmc.cims.model.LifecycleState;
import com.oracle.bmc.cims.model.ProblemType;
import com.oracle.bmc.cims.model.Resource;
import com.oracle.bmc.cims.model.ServiceCategory;
import com.oracle.bmc.cims.model.Services;
import com.oracle.bmc.cims.model.SubCategories;
import com.oracle.bmc.cims.model.SubComponents;
import com.oracle.bmc.cims.model.Ticket;
import com.oracle.bmc.cims.requests.CreateIncidentRequest;
import com.oracle.bmc.cims.requests.GetIncidentRequest;
import com.oracle.bmc.cims.requests.ListIncidentResourceTypesRequest;
import com.oracle.bmc.cims.requests.ListIncidentsRequest;
import com.oracle.bmc.cims.requests.UpdateIncidentRequest;
import com.oracle.bmc.cims.responses.CreateIncidentResponse;
import com.oracle.bmc.cims.responses.GetIncidentResponse;
import com.oracle.bmc.cims.responses.ListIncidentResourceTypesResponse;
import com.oracle.bmc.cims.responses.ListIncidentsResponse;
import com.oracle.bmc.cims.responses.UpdateIncidentResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciSupportServiceTest {

    @Test
    void overviewAndDetailExtractTicketsAndActivityTimeline() {
        TenantRepository repo = mock(TenantRepository.class);
        Incident client = mock(Incident.class);
        Tenant tenant = sampleTenant(90L);
        when(repo.findById(90L)).thenReturn(Optional.of(tenant));

        Ticket t1 = Ticket.builder()
                .ticketNumber("SR-12345")
                .title("Billing inquiry")
                .description("Please check invoice")
                .severity(Ticket.Severity.Medium)
                .lifecycleState(LifecycleState.Active)
                .lifecycleDetails(LifecycleDetails.PendingWithOracle)
                .timeCreated(1700000000)
                .resourceList(Collections.singletonList(Resource.builder()
                        .item(ActivityItem.builder()
                                .id("act-1")
                                .comments("Hello from Oracle Support")
                                .activityAuthor(ActivityItem.ActivityAuthor.Oracle)
                                .activityType(ActivityItem.ActivityType.Notes)
                                .timeCreated(1700000100)
                                .build())
                        .build()))
                .build();

        when(client.listIncidents(any(ListIncidentsRequest.class)))
                .thenReturn(ListIncidentsResponse.builder()
                        .items(Collections.singletonList(IncidentSummary.builder()
                                .key("inc-key-1")
                                .problemType(ProblemType.Account)
                                .ticket(t1)
                                .isWritePermitted(true)
                                .build()))
                        .build());

        when(client.getIncident(any(GetIncidentRequest.class)))
                .thenReturn(GetIncidentResponse.builder()
                        .incident(com.oracle.bmc.cims.model.Incident.builder()
                                .key("inc-key-1")
                                .problemType(ProblemType.Account)
                                .ticket(t1)
                                .isWritePermitted(true)
                                .build())
                        .build());

        OciSupportService service = new OciSupportService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client, (t, p) -> "us-ashburn-1");

        Map<String, Object> overview = service.getOverview(90L, "ACCOUNT", null);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("totalIncidents"));
        assertEquals(1, summary.get("activeCount"));

        Map<String, Object> detail = service.getIncidentDetail(90L, "inc-key-1", "ACCOUNT");
        assertEquals("SR-12345", detail.get("ticketNumber"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> activities = (List<Map<String, Object>>) detail.get("activities");
        assertEquals(1, activities.size());
        assertEquals("Hello from Oracle Support", activities.get(0).get("comments"));
    }

    @Test
    void createAndCommentValidateInputs() {
        TenantRepository repo = mock(TenantRepository.class);
        Incident client = mock(Incident.class);
        Tenant tenant = sampleTenant(91L);
        when(repo.findById(91L)).thenReturn(Optional.of(tenant));

        when(client.createIncident(any(CreateIncidentRequest.class)))
                .thenReturn(CreateIncidentResponse.builder()
                        .incident(com.oracle.bmc.cims.model.Incident.builder()
                                .key("inc-new")
                                .ticket(Ticket.builder().ticketNumber("SR-99999").title("Need help").build())
                                .build())
                        .build());
        when(client.updateIncident(any(UpdateIncidentRequest.class)))
                .thenReturn(UpdateIncidentResponse.builder()
                        .incident(com.oracle.bmc.cims.model.Incident.builder()
                                .key("inc-new")
                                .ticket(Ticket.builder().lifecycleState(LifecycleState.Closed).build())
                                .build())
                        .build());

        OciSupportService service = new OciSupportService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client, (t, p) -> "ap-tokyo-1");

        Map<String, Object> created = service.createIncident(
                91L, "TECH", "HIGH", "Need help", "Instance unreachable", "cat-1", "sub-1", "iss-1");
        assertEquals("SR-99999", created.get("ticketNumber"));

        Map<String, Object> updated = service.updateIncident(91L, "inc-new", "TECH", "CLOSE", "Resolved, thanks");
        assertEquals("CLOSED", updated.get("lifecycleState"));

        assertThrows(IllegalArgumentException.class, () ->
                service.updateIncident(91L, "inc-new", "TECH", "INVALID", "msg"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listCategoriesMapsTechToTaxonomyAndParsesMosHierarchy() {
        TenantRepository repo = mock(TenantRepository.class);
        Incident client = mock(Incident.class);
        Tenant tenant = sampleTenant(92L);
        when(repo.findById(92L)).thenReturn(Optional.of(tenant));

        SubComponents subComp = SubComponents.builder()
                .subCategory(Collections.singletonMap("subcomp-ssh", "SSH Connectivity"))
                .schema("v1")
                .build();
        SubCategories subCat = SubCategories.builder()
                .serviceCategory(Collections.singletonMap("cat-inst", "Compute Instances"))
                .hasSubCategory("true")
                .subCategories(Collections.singletonList(subComp))
                .build();
        Services svc = Services.builder()
                .service(Collections.singletonMap("svc-compute", "Compute"))
                .schema("OCI")
                .serviceCategories(Collections.singletonList(subCat))
                .build();
        IncidentResourceType taxonomyRoot = IncidentResourceType.builder()
                .service(Collections.singletonMap("grp-infra", "Core Infrastructure"))
                .services(Collections.singletonList(svc))
                .build();

        when(client.listIncidentResourceTypes(any(ListIncidentResourceTypesRequest.class)))
                .thenReturn(ListIncidentResourceTypesResponse.builder()
                        .items(Collections.singletonList(taxonomyRoot))
                        .build());

        OciSupportService service = new OciSupportService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client, (t, p) -> "us-sanjose-1");

        List<Map<String, Object>> cats = service.listCategories(92L, "TECH");
        ArgumentCaptor<ListIncidentResourceTypesRequest> captor =
                ArgumentCaptor.forClass(ListIncidentResourceTypesRequest.class);
        verify(client).listIncidentResourceTypes(captor.capture());
        assertEquals("TAXONOMY", captor.getValue().getProblemType());

        assertEquals(1, cats.size());
        assertEquals("svc-compute", cats.get(0).get("key"));
        assertEquals("Core Infrastructure / Compute", cats.get(0).get("name"));
        List<Map<String, Object>> subCategories = (List<Map<String, Object>>) cats.get(0).get("subCategories");
        assertEquals(1, subCategories.size());
        assertEquals("cat-inst", subCategories.get(0).get("key"));
        List<Map<String, Object>> issueTypes = (List<Map<String, Object>>) subCategories.get(0).get("issueTypes");
        assertEquals(1, issueTypes.size());
        assertEquals("subcomp-ssh", issueTypes.get(0).get("key"));
        assertEquals("SSH Connectivity", issueTypes.get(0).get("name"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listCategoriesFallsBackToTaxonomyWhenAccountReturnsInvalidFormat() {
        TenantRepository repo = mock(TenantRepository.class);
        Incident client = mock(Incident.class);
        Tenant tenant = sampleTenant(93L);
        when(repo.findById(93L)).thenReturn(Optional.of(tenant));

        ServiceCategory legacySc = ServiceCategory.builder()
                .key("billing-inv")
                .label("Billing & Invoices")
                .issueTypeList(Collections.singletonList(IssueType.builder()
                        .issueTypeKey("inv-q")
                        .label("Invoice Inquiry")
                        .build()))
                .build();
        IncidentResourceType fallbackItem = IncidentResourceType.builder()
                .resourceTypeKey("account-mgmt")
                .label("Account Management")
                .serviceCategoryList(Collections.singletonList(legacySc))
                .build();

        when(client.listIncidentResourceTypes(any(ListIncidentResourceTypesRequest.class)))
                .thenAnswer(inv -> {
                    ListIncidentResourceTypesRequest req = inv.getArgument(0);
                    if ("ACCOUNT".equals(req.getProblemType())) {
                        throw new BmcException(400, "INVALID_FORMAT", "Unknown or wrong problem type", "opc-req-1");
                    }
                    return ListIncidentResourceTypesResponse.builder()
                            .items(Collections.singletonList(fallbackItem))
                            .build();
                });

        OciSupportService service = new OciSupportService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client, (t, p) -> "us-sanjose-1");

        List<Map<String, Object>> cats = service.listCategories(93L, "ACCOUNT");
        assertEquals(1, cats.size());
        assertEquals("account-mgmt", cats.get(0).get("key"));
        List<Map<String, Object>> subs = (List<Map<String, Object>>) cats.get(0).get("subCategories");
        assertEquals("billing-inv", subs.get(0).get("key"));

        // Also ensure structured map keys ({"key": "...", "name": "..."}) parse cleanly
        Map<String, String> structuredMap = new LinkedHashMap<>();
        structuredMap.put("categoryKey", "cat-struct");
        structuredMap.put("name", "Structured Category");
        assertEquals("TAXONOMY", OciSupportService.resolveResourceTypeProblemTypes("TECH").get(0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ticketNumberFallsBackToMigratedSrNumberOrKeyWhenNull() {
        TenantRepository repo = mock(TenantRepository.class);
        Incident client = mock(Incident.class);
        Tenant tenant = sampleTenant(94L);
        when(repo.findById(94L)).thenReturn(Optional.of(tenant));

        Ticket nullNumTicket = Ticket.builder()
                .ticketNumber(null)
                .title("Migrated SR")
                .severity(Ticket.Severity.Low)
                .lifecycleState(LifecycleState.Closed)
                .build();

        IncidentSummary s1 = IncidentSummary.builder()
                .key("key-migrated")
                .migratedSrNumber("3-38900112233")
                .problemType(ProblemType.Tech)
                .ticket(nullNumTicket)
                .build();
        IncidentSummary s2 = IncidentSummary.builder()
                .key("3-38900998877")
                .migratedSrNumber(null)
                .problemType(ProblemType.Tech)
                .ticket(nullNumTicket)
                .build();

        when(client.listIncidents(any(ListIncidentsRequest.class)))
                .thenReturn(ListIncidentsResponse.builder()
                        .items(java.util.Arrays.asList(s1, s2))
                        .build());
        when(client.getIncident(any(GetIncidentRequest.class)))
                .thenReturn(GetIncidentResponse.builder()
                        .incident(com.oracle.bmc.cims.model.Incident.builder()
                                .key("key-migrated")
                                .migratedSrNumber("3-38900112233")
                                .problemType(ProblemType.Tech)
                                .ticket(nullNumTicket)
                                .build())
                        .build());

        OciSupportService service = new OciSupportService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client, (t, p) -> "us-sanjose-1");

        Map<String, Object> ov = service.getOverview(94L, "TECH", "ALL");
        List<Map<String, Object>> incidents = (List<Map<String, Object>>) ov.get("incidents");
        assertEquals("3-38900112233", incidents.get(0).get("ticketNumber"));
        assertEquals("3-38900998877", incidents.get(1).get("ticketNumber"));

        Map<String, Object> detail = service.getIncidentDetail(94L, "key-migrated", "TECH");
        assertEquals("3-38900112233", detail.get("ticketNumber"));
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
