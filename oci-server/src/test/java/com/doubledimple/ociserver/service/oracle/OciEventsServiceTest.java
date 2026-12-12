package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.events.Events;
import com.oracle.bmc.events.model.ActionList;
import com.oracle.bmc.events.model.NotificationServiceAction;
import com.oracle.bmc.events.model.Rule;
import com.oracle.bmc.events.model.RuleSummary;
import com.oracle.bmc.events.requests.CreateRuleRequest;
import com.oracle.bmc.events.requests.GetRuleRequest;
import com.oracle.bmc.events.requests.ListRulesRequest;
import com.oracle.bmc.events.requests.UpdateRuleRequest;
import com.oracle.bmc.events.responses.CreateRuleResponse;
import com.oracle.bmc.events.responses.GetRuleResponse;
import com.oracle.bmc.events.responses.ListRulesResponse;
import com.oracle.bmc.events.responses.UpdateRuleResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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

class OciEventsServiceTest {

    @Test
    void overviewLoadsRulesWithActionsAndProvidesTemplates() {
        TenantRepository repo = mock(TenantRepository.class);
        Events client = mock(Events.class);
        Tenant tenant = sampleTenant(80L);
        when(repo.findById(80L)).thenReturn(Optional.of(tenant));

        RuleSummary rs = RuleSummary.builder()
                .id("rule-1")
                .displayName("IAM Watch")
                .condition("{\"eventType\":[\"com.oraclecloud.identitycontrolplane.createuser\"]}")
                .isEnabled(true)
                .lifecycleState(Rule.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        when(client.listRules(any(ListRulesRequest.class)))
                .thenReturn(ListRulesResponse.builder().items(Collections.singletonList(rs)).build());

        NotificationServiceAction action = NotificationServiceAction.builder()
                .id("act-1")
                .isEnabled(true)
                .topicId("ocid1.onstopic.oc1..t1")
                .build();
        when(client.getRule(any(GetRuleRequest.class)))
                .thenReturn(GetRuleResponse.builder()
                        .rule(Rule.builder()
                                .id("rule-1")
                                .actions(ActionList.builder().actions(Collections.singletonList(action)).build())
                                .build())
                        .build());

        OciEventsService service = new OciEventsService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> overview = service.getOverview(80L);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("totalRules"));
        assertEquals(1, summary.get("enabledRules"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> templates = (List<Map<String, Object>>) overview.get("templates");
        assertTrue(templates.size() >= 4);
    }

    @Test
    void createRuleSupportsPresetTemplateAndValidatesCustomCondition() {
        TenantRepository repo = mock(TenantRepository.class);
        Events client = mock(Events.class);
        Tenant tenant = sampleTenant(81L);
        when(repo.findById(81L)).thenReturn(Optional.of(tenant));

        when(client.createRule(any(CreateRuleRequest.class)))
                .thenReturn(CreateRuleResponse.builder()
                        .rule(Rule.builder().id("rule-new").displayName("IAM Guard").isEnabled(true).build())
                        .build());
        when(client.updateRule(any(UpdateRuleRequest.class)))
                .thenReturn(UpdateRuleResponse.builder()
                        .rule(Rule.builder().id("rule-new").isEnabled(false).build())
                        .build());

        OciEventsService service = new OciEventsService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> created = service.createRule(
                81L, "IAM Guard", "Prevent hijack", "IAM_SECURITY", null, "ocid1.onstopic.oc1..t1", true);
        assertEquals("rule-new", created.get("id"));

        ArgumentCaptor<CreateRuleRequest> cap = ArgumentCaptor.forClass(CreateRuleRequest.class);
        verify(client).createRule(cap.capture());
        assertTrue(cap.getValue().getCreateRuleDetails().getCondition().contains("uploadapikey"));

        Map<String, Object> toggled = service.toggleRule(81L, "rule-new", false);
        assertEquals(Boolean.FALSE, toggled.get("isEnabled"));

        assertThrows(IllegalArgumentException.class, () -> OciEventsService.validateConditionJson("not json"));
        assertThrows(IllegalArgumentException.class, () -> OciEventsService.validateConditionJson("{\"foo\":\"bar\"}"));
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
