package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.cloudguard.CloudGuard;
import com.oracle.bmc.cloudguard.model.CloudGuardStatus;
import com.oracle.bmc.cloudguard.model.Configuration;
import com.oracle.bmc.cloudguard.model.Problem;
import com.oracle.bmc.cloudguard.model.ProblemCollection;
import com.oracle.bmc.cloudguard.model.ProblemLifecycleDetail;
import com.oracle.bmc.cloudguard.model.ProblemLifecycleState;
import com.oracle.bmc.cloudguard.model.ProblemSummary;
import com.oracle.bmc.cloudguard.model.RiskLevel;
import com.oracle.bmc.cloudguard.model.SecurityRating;
import com.oracle.bmc.cloudguard.model.SecurityScoreAggregation;
import com.oracle.bmc.cloudguard.model.SecurityScoreAggregationCollection;
import com.oracle.bmc.cloudguard.requests.GetConfigurationRequest;
import com.oracle.bmc.cloudguard.requests.GetProblemRequest;
import com.oracle.bmc.cloudguard.requests.ListProblemsRequest;
import com.oracle.bmc.cloudguard.requests.RequestSecurityScoresRequest;
import com.oracle.bmc.cloudguard.requests.UpdateProblemStatusRequest;
import com.oracle.bmc.cloudguard.responses.GetConfigurationResponse;
import com.oracle.bmc.cloudguard.responses.GetProblemResponse;
import com.oracle.bmc.cloudguard.responses.ListProblemsResponse;
import com.oracle.bmc.cloudguard.responses.RequestSecurityScoresResponse;
import com.oracle.bmc.cloudguard.responses.UpdateProblemStatusResponse;
import org.junit.jupiter.api.Test;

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

class OciCloudGuardServiceTest {

    @Test
    void overviewSwitchesToReportingRegionAndAggregatesProblemsAndScore() {
        TenantRepository repo = mock(TenantRepository.class);
        CloudGuard client = mock(CloudGuard.class);
        Tenant tenant = sampleTenant(60L);
        when(repo.findById(60L)).thenReturn(Optional.of(tenant));

        when(client.getConfiguration(any(GetConfigurationRequest.class)))
                .thenReturn(GetConfigurationResponse.builder()
                        .configuration(Configuration.builder()
                                .status(CloudGuardStatus.Enabled)
                                .reportingRegion("us-ashburn-1")
                                .build())
                        .build());

        when(client.requestSecurityScores(any(RequestSecurityScoresRequest.class)))
                .thenReturn(RequestSecurityScoresResponse.builder()
                        .securityScoreAggregationCollection(SecurityScoreAggregationCollection.builder()
                                .items(Collections.singletonList(SecurityScoreAggregation.builder()
                                        .securityScore(82)
                                        .securityRating(SecurityRating.Good)
                                        .build()))
                                .build())
                        .build());

        ProblemSummary p1 = ProblemSummary.builder()
                .id("prob-1")
                .detectorRuleId("BUCKET_IS_PUBLIC")
                .riskLevel(RiskLevel.Critical)
                .resourceName("public-bucket")
                .resourceType("Bucket")
                .lifecycleState(ProblemLifecycleState.Active)
                .lifecycleDetail(ProblemLifecycleDetail.Open)
                .region("ap-tokyo-1")
                .timeLastDetected(new Date())
                .build();
        ProblemSummary p2 = ProblemSummary.builder()
                .id("prob-2")
                .detectorRuleId("OPEN_SSH_PORT")
                .riskLevel(RiskLevel.High)
                .resourceName("default-sl")
                .resourceType("SecurityList")
                .lifecycleState(ProblemLifecycleState.Active)
                .lifecycleDetail(ProblemLifecycleDetail.Open)
                .region("ap-tokyo-1")
                .timeLastDetected(new Date())
                .build();

        when(client.listProblems(any(ListProblemsRequest.class)))
                .thenReturn(ListProblemsResponse.builder()
                        .problemCollection(ProblemCollection.builder().items(Arrays.asList(p2, p1)).build())
                        .build());

        OciCloudGuardService service = new OciCloudGuardService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        Map<String, Object> overview = service.getOverview(60L, null, null);
        verify(client).setRegion("ap-tokyo-1");
        verify(client).setRegion("us-ashburn-1");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(Boolean.TRUE, summary.get("enabled"));
        assertEquals(82, summary.get("securityScore"));
        assertEquals("GOOD", summary.get("securityRating"));
        assertEquals(2, summary.get("totalProblems"));
        assertEquals(1, summary.get("criticalCount"));
        assertEquals(1, summary.get("highCount"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> problems = (List<Map<String, Object>>) overview.get("problems");
        assertEquals("prob-1", problems.get(0).get("id"));
    }

    @Test
    void problemDetailAndStatusUpdateWorkWithValidation() {
        TenantRepository repo = mock(TenantRepository.class);
        CloudGuard client = mock(CloudGuard.class);
        Tenant tenant = sampleTenant(61L);
        when(repo.findById(61L)).thenReturn(Optional.of(tenant));

        when(client.getConfiguration(any(GetConfigurationRequest.class)))
                .thenReturn(GetConfigurationResponse.builder()
                        .configuration(Configuration.builder()
                                .status(CloudGuardStatus.Enabled)
                                .reportingRegion("ap-tokyo-1")
                                .build())
                        .build());
        when(client.getProblem(any(GetProblemRequest.class)))
                .thenReturn(GetProblemResponse.builder()
                        .problem(Problem.builder()
                                .id("prob-1")
                                .detectorRuleId("BUCKET_IS_PUBLIC")
                                .description("Bucket allows public read")
                                .recommendation("Disable public access")
                                .riskLevel(RiskLevel.Critical)
                                .lifecycleDetail(ProblemLifecycleDetail.Open)
                                .build())
                        .build());
        when(client.updateProblemStatus(any(UpdateProblemStatusRequest.class)))
                .thenReturn(UpdateProblemStatusResponse.builder()
                        .problem(Problem.builder()
                                .id("prob-1")
                                .lifecycleDetail(ProblemLifecycleDetail.Dismissed)
                                .build())
                        .build());

        OciCloudGuardService service = new OciCloudGuardService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        Map<String, Object> detail = service.getProblemDetail(61L, "prob-1");
        assertEquals("Disable public access", detail.get("recommendation"));

        Map<String, Object> updated = service.updateProblemStatus(61L, "prob-1", "DISMISSED", "Intentional public site");
        assertEquals("DISMISSED", updated.get("lifecycleDetail"));

        assertThrows(IllegalArgumentException.class, () ->
                service.updateProblemStatus(61L, "prob-1", "DELETED", null));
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
