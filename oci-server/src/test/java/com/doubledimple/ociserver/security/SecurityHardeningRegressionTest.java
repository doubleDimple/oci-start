package com.doubledimple.ociserver.security;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ocicommon.param.PingResult;
import com.doubledimple.ocicommon.utils.PingUtil;
import com.doubledimple.dao.repository.LoginUserRepository;
import com.doubledimple.dao.repository.TelegramUserRepository;
import com.doubledimple.ocimonitor.service.quality.NetworkQualityService;
import com.doubledimple.ociserver.config.MetricsConfig;
import com.doubledimple.ociserver.config.init.Init;
import com.doubledimple.ociserver.config.socket.WebsockifyConfig;
import com.doubledimple.ociserver.config.telegram.TelegramUserService;
import com.doubledimple.ociserver.controller.ApiController;
import com.doubledimple.ociserver.controller.MonitorApiController;
import com.doubledimple.ociserver.controller.SftpController;
import com.doubledimple.ociserver.controller.login.LoginUserController;
import com.doubledimple.ociserver.pojo.request.TelegramConfig;
import com.doubledimple.ociserver.service.impl.TenantServiceImpl;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.login.LoginTenancyGateService;
import com.doubledimple.ociserver.service.login.LoginUserService;
import com.doubledimple.ociserver.service.oracle.impl.OciNetBootServiceImpl;
import com.doubledimple.ociserver.utils.oracle.OciCliUtils;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.filter.CorsFilter;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityHardeningRegressionTest {

    @Test
    void corsConfigurationNeverAllowsWildcardWithCredentials() {
        CorsConfiguration defaultCfg = ReflectionTestUtils.invokeMethod(
                MetricsConfig.class, "buildCorsConfiguration", "");
        assertNotNull(defaultCfg);
        assertNull(defaultCfg.getAllowedOrigins());
        assertNotNull(defaultCfg.getAllowedOriginPatterns());
        assertFalse(defaultCfg.getAllowedOriginPatterns().contains("*"));
        assertTrue(defaultCfg.getAllowedOriginPatterns().contains("http://localhost:*"));

        CorsConfiguration wildcardAttempt = ReflectionTestUtils.invokeMethod(
                MetricsConfig.class, "buildCorsConfiguration", "*, https://panel.example.com");
        assertNotNull(wildcardAttempt);
        assertNotNull(wildcardAttempt.getAllowedOrigins());
        assertEquals(1, wildcardAttempt.getAllowedOrigins().size());
        assertEquals("https://panel.example.com", wildcardAttempt.getAllowedOrigins().get(0));
    }

    @Test
    void corsFilterAllowsSameOriginRequestsBehindHttpsReverseProxyAndBlocksCrossOrigin() throws Exception {
        MetricsConfig metricsConfig = new MetricsConfig();
        ReflectionTestUtils.setField(metricsConfig, "allowedOriginsProperty", "");
        CorsFilter corsFilter = metricsConfig.corsFilter();

        // 1. HTTPS Nginx reverse proxy serving ES module script (<script type="module" crossorigin>)
        //    with server.forward-headers-strategy=none (Tomcat sees http:80 while browser sends Origin: https://...)
        MockHttpServletRequest assetReq = new MockHttpServletRequest("GET", "/assets/index-D8Tr9H6y.js");
        assetReq.setScheme("http");
        assetReq.setServerName("panel.example.com");
        assetReq.setServerPort(80);
        assetReq.addHeader("Host", "panel.example.com");
        assetReq.addHeader("Origin", "https://panel.example.com");
        assetReq.addHeader("X-Forwarded-Proto", "https");
        MockHttpServletResponse assetResp = new MockHttpServletResponse();
        MockFilterChain assetChain = new MockFilterChain();
        corsFilter.doFilter(assetReq, assetResp, assetChain);
        assertEquals(200, assetResp.getStatus(), "Same-origin HTTPS proxied JS bundle must not be rejected with 403");
        assertNotNull(assetChain.getRequest(), "Filter chain must continue for same-origin proxied assets");
        assertNull(assetResp.getHeader("Access-Control-Allow-Origin"),
                "Same-origin bypass must not emit Access-Control-Allow-Origin");

        // 2. HTTPS Nginx reverse proxy on custom port with Host: $host (port stripped) or Host: $http_host
        MockHttpServletRequest loginReq = new MockHttpServletRequest("POST", "/perform_login");
        loginReq.setScheme("http");
        loginReq.setServerName("panel.example.com");
        loginReq.setServerPort(9856);
        loginReq.addHeader("Host", "panel.example.com");
        loginReq.addHeader("Origin", "https://panel.example.com:8443");
        MockHttpServletResponse loginResp = new MockHttpServletResponse();
        MockFilterChain loginChain = new MockFilterChain();
        corsFilter.doFilter(loginReq, loginResp, loginChain);
        assertEquals(200, loginResp.getStatus());
        assertNotNull(loginChain.getRequest());
        assertNull(loginResp.getHeader("Access-Control-Allow-Origin"));

        // 3. Cross-origin attacker must still be rejected with 403 Invalid CORS request
        MockHttpServletRequest evilReq = new MockHttpServletRequest("GET", "/assets/index-D8Tr9H6y.js");
        evilReq.setScheme("http");
        evilReq.setServerName("panel.example.com");
        evilReq.setServerPort(80);
        evilReq.addHeader("Host", "panel.example.com");
        evilReq.addHeader("Origin", "https://evil.example.net");
        MockHttpServletResponse evilResp = new MockHttpServletResponse();
        MockFilterChain evilChain = new MockFilterChain();
        corsFilter.doFilter(evilReq, evilResp, evilChain);
        assertEquals(403, evilResp.getStatus());
        assertNull(evilChain.getRequest());

        // 4. Local Vite dev server cross-port CORS still gets explicit ACAO + credentials headers
        MockHttpServletRequest devReq = new MockHttpServletRequest("GET", "/api/auth/bootstrap");
        devReq.setScheme("http");
        devReq.setServerName("localhost");
        devReq.setServerPort(9856);
        devReq.addHeader("Host", "localhost:9856");
        devReq.addHeader("Origin", "http://localhost:5173");
        MockHttpServletResponse devResp = new MockHttpServletResponse();
        MockFilterChain devChain = new MockFilterChain();
        corsFilter.doFilter(devReq, devResp, devChain);
        assertEquals(200, devResp.getStatus());
        assertNotNull(devChain.getRequest());
        assertEquals("http://localhost:5173", devResp.getHeader("Access-Control-Allow-Origin"));
        assertEquals("true", devResp.getHeader("Access-Control-Allow-Credentials"));
    }

    @Test
    void websockifyNeverMountsTmpOrUsesShell() {
        String defaultHost = ReflectionTestUtils.invokeMethod(WebsockifyConfig.class, "resolveBindHost", (Object) null);
        assertEquals("127.0.0.1", defaultHost);
        String rejectedHost = ReflectionTestUtils.invokeMethod(WebsockifyConfig.class, "resolveBindHost", "0.0.0.0; id");
        assertEquals("127.0.0.1", rejectedHost);

        List<String> args = ReflectionTestUtils.invokeMethod(
                WebsockifyConfig.class, "buildWebsockifyCommand", "python3 -m websockify", "127.0.0.1", 16080, 15900);
        assertNotNull(args);
        assertEquals("python3", args.get(0));
        assertEquals("-m", args.get(1));
        assertEquals("websockify", args.get(2));
        assertEquals("127.0.0.1:16080", args.get(3));
        assertEquals("127.0.0.1:15900", args.get(4));
        assertFalse(args.stream().anyMatch(arg -> arg.contains("--web") || arg.contains("/tmp")));
    }

    @Test
    void monitorRequiresAgentCredentialsAndLegacyEndpointsStayRemoved() throws Exception {
        boolean hasReportMetrics = Arrays.stream(ApiController.class.getDeclaredMethods())
                .map(Method::getName)
                .anyMatch("reportMetrics"::equals);
        assertFalse(hasReportMetrics, "Legacy /api/metrics/reportMetrics endpoint must be removed");

        boolean hasDownload = Arrays.stream(MonitorApiController.class.getDeclaredMethods())
                .map(Method::getName)
                .anyMatch("downloadScript"::equals);
        assertFalse(hasDownload, "Anonymous monitor script download must stay disabled");

        MonitorApiController controller = new MonitorApiController();
        ReflectionTestUtils.setField(controller, "networkQualityService", new NetworkQualityService());
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/monitor/report").contentType("application/json").content("{\"token\":\"vm-1\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void uploadedKeyAndSftpFilenamesBlockPathTraversal() {
        String keyName = ReflectionTestUtils.invokeMethod(
                TenantServiceImpl.class, "buildSafeUploadedKeyFileName", "../../etc/evil.pem");
        assertNotNull(keyName);
        assertTrue(keyName.startsWith("oci_key_"));
        assertTrue(keyName.endsWith(".pem"));
        assertFalse(keyName.contains(".."));
        assertFalse(keyName.contains("/"));

        assertThrows(IllegalArgumentException.class, () ->
                ReflectionTestUtils.invokeMethod(SftpController.class, "sanitizeUploadFileName", ".."));
        assertThrows(IllegalArgumentException.class, () ->
                ReflectionTestUtils.invokeMethod(SftpController.class, "sanitizeUploadFileName", "a..b.txt"));
        String cleanSftpName = ReflectionTestUtils.invokeMethod(
                SftpController.class, "sanitizeUploadFileName", "/tmp/dir/report.log");
        assertEquals("report.log", cleanSftpName);
    }

    @Test
    void pingUtilRejectsShellMetacharactersAndOptionInjection() {
        PingResult injected = PingUtil.ping("1.1.1.1; id", 1000);
        assertFalse(injected.isReachable());
        assertEquals("Invalid host", injected.getStatistics());

        PingResult optionInjected = PingUtil.ping("-c 1 127.0.0.1", 1000);
        assertFalse(optionInjected.isReachable());
        assertEquals("Invalid host", optionInjected.getStatistics());
    }

    @Test
    void netBootSshUsesDirectProcessBuilderAndRejectsInjection() {
        ProcessBuilder pb = ReflectionTestUtils.invokeMethod(
                OciNetBootServiceImpl.class,
                "buildSerialSshProcessBuilder",
                "/tmp/key.pem",
                "ocid1.instanceconsoleconnection.oc1..abc",
                "instance-console.us-phoenix-1.oci.oraclecloud.com",
                "ocid1.instance.oc1..xyz"
        );
        assertNotNull(pb);
        assertEquals("ssh", pb.command().get(0));
        assertFalse(pb.command().contains("/bin/bash"));

        assertThrows(IllegalArgumentException.class, () -> ReflectionTestUtils.invokeMethod(
                OciNetBootServiceImpl.class,
                "buildSerialSshProcessBuilder",
                "/tmp/key.pem; rm -rf /",
                "conn1",
                "proxy.example.com",
                "target"
        ));

        assertThrows(UnsupportedOperationException.class, () ->
                OciCliUtils.connectToInstanceConsole("ssh user@host"));
    }

    @Test
    void telegramBotRejectsUnauthorizedStrangersEvenWhenUserTableIsEmpty() {
        TelegramUserService service = new TelegramUserService();
        TelegramUserRepository repo = mock(TelegramUserRepository.class);
        SystemConfigService configService = mock(SystemConfigService.class);
        when(repo.findAll()).thenReturn(Collections.emptyList());

        TelegramConfig cfg = new TelegramConfig();
        cfg.setEnabled(true);
        cfg.setChatId("123456789");
        when(configService.getTelegramConfig()).thenReturn(cfg);
        ReflectionTestUtils.setField(service, "telegramUserRepository", repo);
        ReflectionTestUtils.setField(service, "systemConfigService", configService);

        // Stranger cannot hijack bot even before owner runs /active
        assertFalse(service.checkUser(999999999L, 999999999L));
        // Group chat mismatch rejected
        assertFalse(service.checkUser(123456789L, -100123456L));
        // Configured private chat owner is allowed
        assertTrue(service.checkUser(123456789L, 123456789L));

        // Disabled config rejects everyone
        cfg.setEnabled(false);
        assertFalse(service.checkUser(123456789L, 123456789L));
    }

    @Test
    void disTurnstileRequiresDirectLoopbackAndConsumesTokenOnce() {
        String previous = Init.turnstileBypassToken;
        try {
            Init.turnstileBypassToken = "0123456789abcdef0123456789abcdef";
            LoginUserController controller = new LoginUserController();
            SystemConfigService configService = mock(SystemConfigService.class);
            ReflectionTestUtils.setField(controller, "systemConfigService", configService);

            // External IP rejected
            MockHttpServletRequest external = new MockHttpServletRequest("GET", "/api/disTurnstile");
            external.setRemoteAddr("203.0.113.5");
            assertFalse(controller.disTurnstile(Init.turnstileBypassToken, external).isSuccess());

            // Proxied loopback rejected
            MockHttpServletRequest proxied = new MockHttpServletRequest("GET", "/api/disTurnstile");
            proxied.setRemoteAddr("127.0.0.1");
            proxied.addHeader("X-Forwarded-For", "203.0.113.5");
            assertFalse(controller.disTurnstile(Init.turnstileBypassToken, proxied).isSuccess());

            // Direct loopback succeeds once and clears token
            MockHttpServletRequest direct = new MockHttpServletRequest("GET", "/api/disTurnstile");
            direct.setRemoteAddr("127.0.0.1");
            ApiResponse ok = controller.disTurnstile("0123456789abcdef0123456789abcdef", direct);
            assertTrue(ok.isSuccess());
            verify(configService, times(1)).disTurnstile();
            assertEquals("", Init.turnstileBypassToken);

            // Replay fails
            assertFalse(controller.disTurnstile("0123456789abcdef0123456789abcdef", direct).isSuccess());
        } finally {
            Init.turnstileBypassToken = previous;
        }
    }

    @Test
    void unknownUsernameRunsDummyBcryptMatchToMitigateTimingOracle() {
        LoginUserService service = new LoginUserService();
        LoginUserRepository repo = mock(LoginUserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(repo.findByUsername("nonexistent")).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(service, "loginUserRepository", repo);
        ReflectionTestUtils.setField(service, "passwordEncoder", encoder);

        assertThrows(LoginUserService.CredentialValidationException.class,
                () -> service.validateCredentials("nonexistent", "candidate-password"));
        verify(encoder, times(1)).matches(eq("candidate-password"), anyString());
    }

    @Test
    void legacyConfigEndpointsStayHiddenBehindUnverifiedTenancyGate() {
        ApiController controller = new ApiController();
        LoginTenancyGateService gate = mock(LoginTenancyGateService.class);
        when(gate.isSessionVerified(any())).thenReturn(false);
        ReflectionTestUtils.setField(controller, "loginTenancyGateService", gate);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/config/mfa-enabled");
        assertFalse(controller.isMessageEnabled(req));
        assertFalse(controller.getMfaEnabled(req));
        Map<String, Object> turnstile = controller.getTurnstileConfig(req);
        assertEquals(Boolean.FALSE, turnstile.get("enabled"));
        assertEquals("", turnstile.get("siteKey"));
    }
}
