package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.budget.Budget;
import com.oracle.bmc.budget.model.AlertRule;
import com.oracle.bmc.budget.model.AlertRuleSummary;
import com.oracle.bmc.budget.model.AlertType;
import com.oracle.bmc.budget.model.BudgetSummary;
import com.oracle.bmc.budget.model.LifecycleState;
import com.oracle.bmc.budget.model.ResetPeriod;
import com.oracle.bmc.budget.model.TargetType;
import com.oracle.bmc.budget.model.ThresholdType;
import com.oracle.bmc.budget.requests.CreateAlertRuleRequest;
import com.oracle.bmc.budget.requests.CreateBudgetRequest;
import com.oracle.bmc.budget.requests.ListAlertRulesRequest;
import com.oracle.bmc.budget.requests.ListBudgetsRequest;
import com.oracle.bmc.budget.responses.CreateAlertRuleResponse;
import com.oracle.bmc.budget.responses.CreateBudgetResponse;
import com.oracle.bmc.budget.responses.ListAlertRulesResponse;
import com.oracle.bmc.budget.responses.ListBudgetsResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciBudgetServiceTest {

    @Test
    void overviewAggregatesSpendUsageAndAlertRulesOnHomeRegion() {
        TenantRepository repo = mock(TenantRepository.class);
        Budget client = mock(Budget.class);
        Tenant tenant = sampleTenant(10L);
        when(repo.findById(10L)).thenReturn(Optional.of(tenant));

        BudgetSummary healthy = BudgetSummary.builder()
                .id("ocid1.budget.oc1..b1")
                .compartmentId(tenant.getTenancy())
                .displayName("AlwaysFree Guard")
                .amount(new BigDecimal("5.00"))
                .actualSpend(new BigDecimal("1.00"))
                .forecastedSpend(new BigDecimal("2.50"))
                .resetPeriod(ResetPeriod.Monthly)
                .targetType(TargetType.Compartment)
                .targets(Collections.singletonList(tenant.getTenancy()))
                .lifecycleState(LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        BudgetSummary exceeded = BudgetSummary.builder()
                .id("ocid1.budget.oc1..b2")
                .compartmentId(tenant.getTenancy())
                .displayName("Overflow Budget")
                .amount(new BigDecimal("1.00"))
                .actualSpend(new BigDecimal("1.50"))
                .forecastedSpend(new BigDecimal("3.00"))
                .resetPeriod(ResetPeriod.Monthly)
                .targetType(TargetType.Compartment)
                .targets(Collections.singletonList(tenant.getTenancy()))
                .lifecycleState(LifecycleState.Active)
                .build();

        when(client.listBudgets(any(ListBudgetsRequest.class)))
                .thenReturn(ListBudgetsResponse.builder().items(Arrays.asList(healthy, exceeded)).build());
        when(client.listAlertRules(any(ListAlertRulesRequest.class))).thenAnswer(inv -> {
            ListAlertRulesRequest req = inv.getArgument(0);
            if ("ocid1.budget.oc1..b1".equals(req.getBudgetId())) {
                return ListAlertRulesResponse.builder().items(Collections.singletonList(
                        AlertRuleSummary.builder()
                                .id("ocid1.alertrule.oc1..r1")
                                .budgetId("ocid1.budget.oc1..b1")
                                .displayName("80% Alert")
                                .type(AlertType.Actual)
                                .threshold(new BigDecimal("80"))
                                .thresholdType(ThresholdType.Percentage)
                                .recipients("ops@example.com")
                                .lifecycleState(LifecycleState.Active)
                                .build()
                )).build();
            }
            return ListAlertRulesResponse.builder().items(Collections.emptyList()).build();
        });

        OciBudgetService service = new OciBudgetService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "us-ashburn-1");

        Map<String, Object> overview = service.getOverview(10L);
        verify(client).setRegion("us-ashburn-1");
        assertEquals("us-ashburn-1", overview.get("homeRegion"));

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(2, summary.get("activeBudgets"));
        assertEquals(1, summary.get("alertRuleCount"));
        assertEquals(1, summary.get("exceededCount"));
        assertEquals(0, summary.get("warningCount"));
        assertEquals(Boolean.TRUE, summary.get("protected"));
        assertEquals(6.0, summary.get("totalBudgetAmount"));
        assertEquals(2.5, summary.get("totalActualSpend"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> budgets = (List<Map<String, Object>>) overview.get("budgets");
        assertEquals("HEALTHY", budgets.get(0).get("status"));
        assertEquals(20.0, budgets.get(0).get("usagePercent"));
        assertEquals("EXCEEDED", budgets.get(1).get("status"));
    }

    @Test
    void createBudgetAlsoCreatesInitialAlertRuleAndValidatesInputs() {
        TenantRepository repo = mock(TenantRepository.class);
        Budget client = mock(Budget.class);
        Tenant tenant = sampleTenant(11L);
        when(repo.findById(11L)).thenReturn(Optional.of(tenant));

        when(client.createBudget(any(CreateBudgetRequest.class)))
                .thenReturn(CreateBudgetResponse.builder()
                        .budget(com.oracle.bmc.budget.model.Budget.builder()
                                .id("ocid1.budget.oc1..new")
                                .displayName("Zero-Bill Guard")
                                .amount(new BigDecimal("1.00"))
                                .build())
                        .build());
        when(client.createAlertRule(any(CreateAlertRuleRequest.class)))
                .thenReturn(CreateAlertRuleResponse.builder()
                        .alertRule(AlertRule.builder()
                                .id("ocid1.alertrule.oc1..new")
                                .budgetId("ocid1.budget.oc1..new")
                                .build())
                        .build());

        OciBudgetService service = new OciBudgetService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        Map<String, Object> created = service.createBudget(
                11L,
                "Monthly-Cost-Budget",
                "月度费用预警",
                new BigDecimal("1.00"),
                1,
                null,
                "FORECAST",
                "PERCENTAGE",
                new BigDecimal("80"),
                "a@example.com, b@example.com",
                "Budget warning"
        );
        assertEquals("ocid1.budget.oc1..new", created.get("id"));
        assertEquals("ocid1.alertrule.oc1..new", created.get("alertRuleId"));

        ArgumentCaptor<CreateAlertRuleRequest> ruleCaptor = ArgumentCaptor.forClass(CreateAlertRuleRequest.class);
        verify(client).createAlertRule(ruleCaptor.capture());
        assertEquals("Monthly-Cost-Budget-Alert", ruleCaptor.getValue().getCreateAlertRuleDetails().getDisplayName());
        assertEquals("a@example.com,b@example.com", ruleCaptor.getValue().getCreateAlertRuleDetails().getRecipients());
        assertEquals(AlertType.Forecast, ruleCaptor.getValue().getCreateAlertRuleDetails().getType());

        assertThrows(IllegalArgumentException.class, () ->
                service.createBudget(11L, "Monthly Cost Budget", null, BigDecimal.ONE, null, null, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createBudget(11L, "月度预算", null, BigDecimal.ONE, null, null, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createBudget(11L, "Bad", null, BigDecimal.ZERO, null, null, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createBudget(11L, "BadEmail", null, BigDecimal.ONE, null, null, "ACTUAL", "PERCENTAGE",
                        new BigDecimal("50"), "not-an-email", null));
    }

    @Test
    void createAlertRuleGeneratesOciCompliantDefaultDisplayNameAndValidatesInput() {
        TenantRepository repo = mock(TenantRepository.class);
        Budget client = mock(Budget.class);
        Tenant tenant = sampleTenant(12L);
        when(repo.findById(12L)).thenReturn(Optional.of(tenant));

        when(client.createAlertRule(any(CreateAlertRuleRequest.class))).thenAnswer(inv -> {
            CreateAlertRuleRequest req = inv.getArgument(0);
            return CreateAlertRuleResponse.builder()
                    .alertRule(AlertRule.builder()
                            .id("ocid1.alertrule.oc1..generated")
                            .budgetId(req.getBudgetId())
                            .displayName(req.getCreateAlertRuleDetails().getDisplayName())
                            .type(req.getCreateAlertRuleDetails().getType())
                            .thresholdType(req.getCreateAlertRuleDetails().getThresholdType())
                            .threshold(req.getCreateAlertRuleDetails().getThreshold())
                            .recipients(req.getCreateAlertRuleDetails().getRecipients())
                            .build())
                    .build();
        });

        OciBudgetService service = new OciBudgetService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        Map<String, Object> pctRule = service.createAlertRule(
                12L,
                "ocid1.budget.oc1..b1",
                null,
                "ACTUAL",
                "PERCENTAGE",
                new BigDecimal("80"),
                "ops@example.com",
                null
        );
        assertEquals("ACTUAL-80PCT", pctRule.get("displayName"));
        assertTrue(String.valueOf(pctRule.get("displayName")).matches("^[a-zA-Z0-9._-]+$"));

        Map<String, Object> absRule = service.createAlertRule(
                12L,
                "ocid1.budget.oc1..b1",
                "   ",
                "FORECAST",
                "ABSOLUTE",
                new BigDecimal("12.50"),
                "ops@example.com",
                null
        );
        assertEquals("FORECAST-12.5", absRule.get("displayName"));
        assertTrue(String.valueOf(absRule.get("displayName")).matches("^[a-zA-Z0-9._-]+$"));

        Map<String, Object> customRule = service.createAlertRule(
                12L,
                "ocid1.budget.oc1..b1",
                "Custom_Rule-1.0",
                "ACTUAL",
                "PERCENTAGE",
                new BigDecimal("90"),
                "ops@example.com",
                null
        );
        assertEquals("Custom_Rule-1.0", customRule.get("displayName"));

        assertThrows(IllegalArgumentException.class, () ->
                service.createAlertRule(12L, "ocid1.budget.oc1..b1", "ACTUAL 80%", "ACTUAL", "PERCENTAGE",
                        new BigDecimal("80"), "ops@example.com", null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createAlertRule(12L, "ocid1.budget.oc1..b1", "费用预警", "ACTUAL", "PERCENTAGE",
                        new BigDecimal("80"), "ops@example.com", null));
        assertThrows(IllegalArgumentException.class, () ->
                service.updateBudget(12L, "ocid1.budget.oc1..b1", "Invalid Name", null, null, null));
    }

    @Test
    void createBudgetTruncatesLongInitialAlertRuleDisplayNameToOciLimit() {
        TenantRepository repo = mock(TenantRepository.class);
        Budget client = mock(Budget.class);
        Tenant tenant = sampleTenant(13L);
        when(repo.findById(13L)).thenReturn(Optional.of(tenant));

        String hundredCharName = String.join("", Collections.nCopies(100, "a"));
        when(client.createBudget(any(CreateBudgetRequest.class)))
                .thenReturn(CreateBudgetResponse.builder()
                        .budget(com.oracle.bmc.budget.model.Budget.builder()
                                .id("ocid1.budget.oc1..long")
                                .displayName(hundredCharName)
                                .amount(new BigDecimal("10.00"))
                                .build())
                        .build());
        when(client.createAlertRule(any(CreateAlertRuleRequest.class)))
                .thenReturn(CreateAlertRuleResponse.builder()
                        .alertRule(AlertRule.builder()
                                .id("ocid1.alertrule.oc1..long")
                                .budgetId("ocid1.budget.oc1..long")
                                .build())
                        .build());

        OciBudgetService service = new OciBudgetService(
                repo,
                t -> mock(SimpleAuthenticationDetailsProvider.class),
                p -> client,
                (t, p) -> "ap-tokyo-1");

        service.createBudget(
                13L,
                hundredCharName,
                null,
                new BigDecimal("10.00"),
                null,
                null,
                "ACTUAL",
                "PERCENTAGE",
                new BigDecimal("80"),
                "ops@example.com",
                null
        );

        ArgumentCaptor<CreateAlertRuleRequest> ruleCaptor = ArgumentCaptor.forClass(CreateAlertRuleRequest.class);
        verify(client).createAlertRule(ruleCaptor.capture());
        String initialRuleName = ruleCaptor.getValue().getCreateAlertRuleDetails().getDisplayName();
        assertEquals(100, initialRuleName.length());
        assertTrue(initialRuleName.endsWith("-Alert"));
        assertTrue(initialRuleName.matches("^[a-zA-Z0-9._-]+$"));
    }

    private static Tenant sampleTenant(Long id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenancy("ocid1.tenancy.oc1..example");
        tenant.setTenantId("ocid1.user.oc1..example");
        tenant.setRegion("us-sanjose-1");
        return tenant;
    }
}
