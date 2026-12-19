package com.doubledimple.ociserver.controller;

import com.doubledimple.dao.entity.NetworkQualityCredential;
import com.doubledimple.dao.repository.NetworkQualityCredentialRepository;
import com.doubledimple.dao.repository.NetworkQualityInstanceRepository;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.ocicommon.param.monitor.MonitorAlert;
import com.doubledimple.ocimonitor.service.MonitorCoreService;
import com.doubledimple.ocimonitor.service.quality.NetworkQualityService;
import com.doubledimple.ociserver.config.SaTokenConfig;
import com.doubledimple.ociserver.config.socker.MonitorWebSocketHandler;
import com.doubledimple.ociserver.service.AlertService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.util.Date;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MonitorReportTest {
    private static final String REPORT = "{\"token\":\"vm-1\",\"cpu\":{\"usage\":23.0},"
            + "\"memory\":{\"total\":1024,\"used\":512},\"network\":{\"rx_rate\":5}}";
    private final OracleInstanceDetailRepository instances = mock(OracleInstanceDetailRepository.class);
    private final MonitorWebSocketHandler socket = mock(MonitorWebSocketHandler.class);
    private final AlertService alerts = mock(AlertService.class);
    private final MonitorCoreService monitor = new MonitorCoreService();
    private NetworkQualityCredential credential;
    private String authorization;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        NetworkQualityService quality = new NetworkQualityService();
        NetworkQualityCredentialRepository credentials = mock(NetworkQualityCredentialRepository.class);
        NetworkQualityInstanceRepository ids = mock(NetworkQualityInstanceRepository.class);
        ReflectionTestUtils.setField(quality, "instances", ids);
        ReflectionTestUtils.setField(quality, "credentials", credentials);
        when(ids.existsById(7L)).thenReturn(true);
        authorization = "Bearer " + quality.issueAgentCredential("7").getToken();
        ArgumentCaptor<NetworkQualityCredential> saved = ArgumentCaptor.forClass(NetworkQualityCredential.class);
        verify(credentials).saveAndFlush(saved.capture());
        credential = saved.getValue();
        when(credentials.findByHash(credential.getPendingHash())).thenReturn(Optional.of(credential));
        when(instances.findMonitorInstanceId(7L)).thenReturn("vm-1");
        ReflectionTestUtils.setField(monitor, "oracleInstanceDetailRepository", instances);

        MonitorApiController controller = new MonitorApiController();
        ReflectionTestUtils.setField(controller, "networkQualityService", quality);
        ReflectionTestUtils.setField(controller, "instanceRepository", instances);
        ReflectionTestUtils.setField(controller, "monitorCoreService", monitor);
        ReflectionTestUtils.setField(controller, "monitorWebSocketHandler", socket);
        ReflectionTestUtils.setField(controller, "alertService", alerts);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private ResultActions report(String auth, String json) throws Exception {
        return mvc.perform(post("/api/monitor/report").header("Authorization", auth)
                .contentType("application/json").content(json));
    }

    @Test
    void onlyReportBypassesBrowserLogin() {
        class Routes extends InterceptorRegistry {
            MappedInterceptor login() { return (MappedInterceptor) getInterceptors().get(0); }
        }
        Routes routes = new Routes();
        new SaTokenConfig().addInterceptors(routes);
        MappedInterceptor login = routes.login();
        AntPathMatcher matcher = new AntPathMatcher();
        assertFalse(login.matches("/api/monitor/report", matcher));
        for (String path : new String[]{"install", "uninstall", "download", "report/extra"}) {
            assertTrue(login.matches("/api/monitor/" + path, matcher));
        }
    }

    @Test
    void wrongExpiredOrRevokedCredentialsAndInvalidReportsHaveNoSideEffects() throws Exception {
        report("Bearer unknown", REPORT).andExpect(status().isUnauthorized());
        report(authorization, REPORT.replace("vm-1", "vm-2")).andExpect(status().isForbidden());
        report(authorization, "{\"token\":\"vm-1\"}").andExpect(status().isBadRequest());
        report(authorization, REPORT.replace("1024", "0")).andExpect(status().isBadRequest());
        credential.setPendingExpiresAt(1L);
        report(authorization, REPORT).andExpect(status().isUnauthorized());
        credential.setPendingHash(null);
        report(authorization, REPORT).andExpect(status().isUnauthorized());
        monitor.flushHeartbeatToDB();
        verify(instances, never()).updateHeartbeat(anyLong(), any());
        verifyNoInteractions(socket, alerts);
    }

    @Test
    void pendingThenActiveAgentRefreshesHeartbeatAndBroadcastsEvenDuringAlertCooldown() throws Exception {
        report(authorization, REPORT).andExpect(status().isOk());
        assertNull(credential.getTokenHash(), "资源上报不能提前激活网络凭据");
        verify(socket).broadcast(argThat(dto -> "vm-1".equals(dto.getToken()) && dto.getNetwork().getRxRate() == 5L));
        verifyNoInteractions(alerts);
        monitor.flushHeartbeatToDB();
        verify(instances).updateHeartbeat(eq(7L), any(Date.class));

        credential.setTokenHash(credential.getPendingHash());
        credential.setPendingHash(null);
        String overload = REPORT.replace("23.0", "98.0");
        report(authorization, overload).andExpect(status().isOk());
        report(authorization, overload).andExpect(status().isOk());
        monitor.flushHeartbeatToDB();
        verify(instances, times(2)).updateHeartbeat(eq(7L), any(Date.class));
        verify(socket, times(3)).broadcast(any());
        ArgumentCaptor<MonitorAlert> alert = ArgumentCaptor.forClass(MonitorAlert.class);
        verify(alerts).sendAlertAsync(alert.capture());
        assertEquals(7L, alert.getValue().getLocalInstanceId().longValue());
    }

    @Test
    void databaseFailuresAndReportsArrivingDuringFlushAreRetried() throws Exception {
        report(authorization, REPORT).andExpect(status().isOk());
        doThrow(new IllegalStateException("temporarily unavailable"))
                .doAnswer(invocation -> {
                    // 确保下一条心跳不和本次写入使用同一毫秒。
                    Date written = invocation.getArgument(1);
                    while (System.currentTimeMillis() == written.getTime()) Thread.yield();
                    report(authorization, REPORT).andExpect(status().isOk());
                    return null;
                }).doNothing().when(instances).updateHeartbeat(eq(7L), any(Date.class));
        for (int i = 0; i < 4; i++) monitor.flushHeartbeatToDB();
        verify(instances, times(3)).updateHeartbeat(eq(7L), any(Date.class));
    }
}
