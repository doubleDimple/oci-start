package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.optimizer.Optimizer;
import com.oracle.bmc.optimizer.model.Action;
import com.oracle.bmc.optimizer.model.ActionType;
import com.oracle.bmc.optimizer.model.CategoryCollection;
import com.oracle.bmc.optimizer.model.CategorySummary;
import com.oracle.bmc.optimizer.model.Importance;
import com.oracle.bmc.optimizer.model.Recommendation;
import com.oracle.bmc.optimizer.model.RecommendationCollection;
import com.oracle.bmc.optimizer.model.RecommendationCount;
import com.oracle.bmc.optimizer.model.RecommendationSummary;
import com.oracle.bmc.optimizer.model.ResourceAction;
import com.oracle.bmc.optimizer.model.ResourceActionCollection;
import com.oracle.bmc.optimizer.model.ResourceActionSummary;
import com.oracle.bmc.optimizer.model.ResourceCount;
import com.oracle.bmc.optimizer.model.Status;
import com.oracle.bmc.optimizer.requests.ListCategoriesRequest;
import com.oracle.bmc.optimizer.requests.ListRecommendationsRequest;
import com.oracle.bmc.optimizer.requests.ListResourceActionsRequest;
import com.oracle.bmc.optimizer.requests.UpdateRecommendationRequest;
import com.oracle.bmc.optimizer.requests.UpdateResourceActionRequest;
import com.oracle.bmc.optimizer.responses.ListCategoriesResponse;
import com.oracle.bmc.optimizer.responses.ListRecommendationsResponse;
import com.oracle.bmc.optimizer.responses.ListResourceActionsResponse;
import com.oracle.bmc.optimizer.responses.UpdateRecommendationResponse;
import com.oracle.bmc.optimizer.responses.UpdateResourceActionResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciCloudAdvisorServiceTest {

    @Test
    void overviewAggregatesCategoriesSavingsAndPendingRecommendations() {
        TenantRepository repo = mock(TenantRepository.class);
        Optimizer client = mock(Optimizer.class);
        Tenant tenant = sampleTenant(40L);
        when(repo.findById(40L)).thenReturn(Optional.of(tenant));

        CategorySummary costCat = CategorySummary.builder()
                .id("cat-cost")
                .name("cost-management-name")
                .description("Cost savings")
                .estimatedCostSaving(24.50)
                .recommendationCounts(Collections.singletonList(
                        RecommendationCount.builder().importance(Importance.High).count(2).build()))
                .resourceCounts(Collections.singletonList(
                        ResourceCount.builder().status(Status.Pending).count(3).build()))
                .build();

        RecommendationSummary rec1 = RecommendationSummary.builder()
                .id("rec-1")
                .categoryId("cat-cost")
                .name("cost-management-underutilized-compute-instances")
                .description("Downsize idle compute instances")
                .importance(Importance.High)
                .status(Status.Pending)
                .estimatedCostSaving(18.25)
                .resourceCounts(Arrays.asList(
                        ResourceCount.builder().status(Status.Pending).count(2).build(),
                        ResourceCount.builder().status(Status.Dismissed).count(1).build()))
                .timeUpdated(new Date())
                .build();
        RecommendationSummary rec2 = RecommendationSummary.builder()
                .id("rec-2")
                .categoryId("cat-cost")
                .name("cost-management-unattached-volumes")
                .description("Delete unattached volumes")
                .importance(Importance.Critical)
                .status(Status.Pending)
                .estimatedCostSaving(6.25)
                .resourceCounts(Collections.singletonList(
                        ResourceCount.builder().status(Status.Pending).count(1).build()))
                .build();

        when(client.listCategories(any(ListCategoriesRequest.class)))
                .thenReturn(ListCategoriesResponse.builder()
                        .categoryCollection(CategoryCollection.builder()
                                .items(Collections.singletonList(costCat)).build())
                        .build());
        when(client.listRecommendations(any(ListRecommendationsRequest.class)))
                .thenReturn(ListRecommendationsResponse.builder()
                        .recommendationCollection(RecommendationCollection.builder()
                                .items(Arrays.asList(rec2, rec1)).build())
                        .build());

        OciCloudAdvisorService service = new OciCloudAdvisorService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "us-ashburn-1");

        Map<String, Object> overview = service.getOverview(40L, null);
        verify(client).setRegion("us-ashburn-1");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("totalCategories"));
        assertEquals(2, summary.get("pendingRecommendations"));
        assertEquals(3, summary.get("totalPendingResources"));
        assertEquals(24.5, summary.get("estimatedMonthlySaving"));
        assertEquals(1, summary.get("criticalCount"));
        assertEquals(1, summary.get("highCount"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recs = (List<Map<String, Object>>) overview.get("recommendations");
        assertEquals("rec-1", recs.get(0).get("id"));
        assertEquals("rec-2", recs.get(1).get("id"));
    }

    @Test
    void listActionsAndStatusUpdatesSupportPostponeAndValidation() {
        TenantRepository repo = mock(TenantRepository.class);
        Optimizer client = mock(Optimizer.class);
        Tenant tenant = sampleTenant(41L);
        when(repo.findById(41L)).thenReturn(Optional.of(tenant));

        ResourceActionSummary action = ResourceActionSummary.builder()
                .id("act-1")
                .recommendationId("rec-1")
                .resourceId("ocid1.volume.oc1..v1")
                .name("orphan-disk")
                .resourceType("Volume")
                .compartmentId(tenant.getTenancy())
                .compartmentName("root")
                .estimatedCostSaving(4.2)
                .status(Status.Pending)
                .action(Action.builder().type(ActionType.KbArticle).description("Detach or delete volume").build())
                .build();

        when(client.listResourceActions(any(ListResourceActionsRequest.class)))
                .thenReturn(ListResourceActionsResponse.builder()
                        .resourceActionCollection(ResourceActionCollection.builder()
                                .items(Collections.singletonList(action)).build())
                        .build());
        when(client.updateRecommendation(any(UpdateRecommendationRequest.class)))
                .thenReturn(UpdateRecommendationResponse.builder()
                        .recommendation(Recommendation.builder().id("rec-1").status(Status.Postponed).build())
                        .build());
        when(client.updateResourceAction(any(UpdateResourceActionRequest.class)))
                .thenReturn(UpdateResourceActionResponse.builder()
                        .resourceAction(ResourceAction.builder().id("act-1").status(Status.Dismissed).build())
                        .build());

        OciCloudAdvisorService service = new OciCloudAdvisorService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        Map<String, Object> actionsResp = service.listResourceActions(41L, "rec-1", "PENDING");
        assertEquals(1, actionsResp.get("count"));

        Map<String, Object> postponed = service.updateRecommendationStatus(41L, "rec-1", "POSTPONED", 14);
        assertEquals("POSTPONED", postponed.get("status"));
        ArgumentCaptor<UpdateRecommendationRequest> recCap = ArgumentCaptor.forClass(UpdateRecommendationRequest.class);
        verify(client).updateRecommendation(recCap.capture());
        assertNotNull(recCap.getValue().getUpdateRecommendationDetails().getTimeStatusEnd());

        Map<String, Object> dismissed = service.updateResourceActionStatus(41L, "act-1", "DISMISSED", null);
        assertEquals("DISMISSED", dismissed.get("status"));

        assertThrows(IllegalArgumentException.class, () ->
                service.updateRecommendationStatus(41L, "rec-1", "IMPLEMENTED", null));
        assertThrows(IllegalArgumentException.class, () ->
                service.updateResourceActionStatus(41L, "act-1", "POSTPONED", 999));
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
