package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.ons.NotificationControlPlane;
import com.oracle.bmc.ons.NotificationDataPlane;
import com.oracle.bmc.ons.model.NotificationTopic;
import com.oracle.bmc.ons.model.NotificationTopicSummary;
import com.oracle.bmc.ons.model.PublishResult;
import com.oracle.bmc.ons.model.Subscription;
import com.oracle.bmc.ons.model.SubscriptionSummary;
import com.oracle.bmc.ons.requests.CreateSubscriptionRequest;
import com.oracle.bmc.ons.requests.CreateTopicRequest;
import com.oracle.bmc.ons.requests.ListSubscriptionsRequest;
import com.oracle.bmc.ons.requests.ListTopicsRequest;
import com.oracle.bmc.ons.requests.PublishMessageRequest;
import com.oracle.bmc.ons.responses.CreateSubscriptionResponse;
import com.oracle.bmc.ons.responses.CreateTopicResponse;
import com.oracle.bmc.ons.responses.ListSubscriptionsResponse;
import com.oracle.bmc.ons.responses.ListTopicsResponse;
import com.oracle.bmc.ons.responses.PublishMessageResponse;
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
import static org.mockito.Mockito.when;

class OciOnsServiceTest {

    @Test
    void overviewGroupsSubscriptionsUnderTopics() {
        TenantRepository repo = mock(TenantRepository.class);
        NotificationControlPlane cp = mock(NotificationControlPlane.class);
        NotificationDataPlane dp = mock(NotificationDataPlane.class);
        Tenant tenant = sampleTenant(70L);
        when(repo.findById(70L)).thenReturn(Optional.of(tenant));

        NotificationTopicSummary topic = NotificationTopicSummary.builder()
                .topicId("ocid1.onstopic.oc1..t1")
                .name("security-alerts")
                .description("Security alerts")
                .compartmentId(tenant.getTenancy())
                .lifecycleState(NotificationTopicSummary.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        when(cp.listTopics(any(ListTopicsRequest.class)))
                .thenReturn(ListTopicsResponse.builder().items(Collections.singletonList(topic)).build());

        SubscriptionSummary activeSub = SubscriptionSummary.builder()
                .id("sub-1")
                .topicId("ocid1.onstopic.oc1..t1")
                .protocol("EMAIL")
                .endpoint("ops-a@example.com")
                .lifecycleState(SubscriptionSummary.LifecycleState.Active)
                .createdTime(System.currentTimeMillis())
                .build();
        SubscriptionSummary pendingSub = SubscriptionSummary.builder()
                .id("sub-2")
                .topicId("ocid1.onstopic.oc1..t1")
                .protocol("CUSTOM_HTTPS")
                .endpoint("https://hook-a.example.com/notify")
                .lifecycleState(SubscriptionSummary.LifecycleState.Pending)
                .createdTime(System.currentTimeMillis())
                .build();
        when(dp.listSubscriptions(any(ListSubscriptionsRequest.class)))
                .thenReturn(ListSubscriptionsResponse.builder().items(Arrays.asList(activeSub, pendingSub)).build());

        OciOnsService service = new OciOnsService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> cp, p -> dp);

        Map<String, Object> overview = service.getOverview(70L);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(1, summary.get("totalTopics"));
        assertEquals(1, summary.get("activeSubscriptions"));
        assertEquals(1, summary.get("pendingSubscriptions"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> topics = (List<Map<String, Object>>) overview.get("topics");
        assertEquals(2, topics.get(0).get("subscriptionCount"));
    }

    @Test
    void createAndPublishValidateInputsAndProtocols() {
        TenantRepository repo = mock(TenantRepository.class);
        NotificationControlPlane cp = mock(NotificationControlPlane.class);
        NotificationDataPlane dp = mock(NotificationDataPlane.class);
        Tenant tenant = sampleTenant(71L);
        when(repo.findById(71L)).thenReturn(Optional.of(tenant));

        when(cp.createTopic(any(CreateTopicRequest.class)))
                .thenReturn(CreateTopicResponse.builder()
                        .notificationTopic(NotificationTopic.builder().topicId("t-new").name("ops_alerts").build())
                        .build());
        when(dp.createSubscription(any(CreateSubscriptionRequest.class)))
                .thenReturn(CreateSubscriptionResponse.builder()
                        .subscription(Subscription.builder().id("s-new").topicId("t-new").protocol("EMAIL").endpoint("u@example.com").build())
                        .build());
        when(dp.publishMessage(any(PublishMessageRequest.class)))
                .thenReturn(PublishMessageResponse.builder()
                        .publishResult(PublishResult.builder().messageId("msg-1").timeStamp(new Date()).build())
                        .build());

        OciOnsService service = new OciOnsService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> cp, p -> dp);

        Map<String, Object> created = service.createTopic(71L, "ops_alerts", "desc");
        assertEquals("t-new", created.get("topicId"));

        Map<String, Object> sub = service.createSubscription(71L, "t-new", "EMAIL", "u@example.com");
        assertEquals("s-new", sub.get("id"));

        Map<String, Object> pub = service.publishMessage(71L, "t-new", "Test", "Hello");
        assertEquals("msg-1", pub.get("messageId"));

        assertThrows(IllegalArgumentException.class, () -> service.createTopic(71L, "bad name!", null));
        assertThrows(IllegalArgumentException.class, () -> service.createSubscription(71L, "t-new", "CUSTOM_HTTPS", "http://insecure.example.com"));
        assertThrows(IllegalArgumentException.class, () -> service.createSubscription(71L, "t-new", "EMAIL", "invalid-email"));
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
