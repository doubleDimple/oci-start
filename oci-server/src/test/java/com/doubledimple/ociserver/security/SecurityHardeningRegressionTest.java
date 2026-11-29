package com.doubledimple.ociserver.security;

import com.doubledimple.ocicommon.param.PingResult;
import com.doubledimple.ocicommon.utils.PingUtil;
import com.doubledimple.ociserver.config.MetricsConfig;
import com.doubledimple.ociserver.config.socket.WebsockifyConfig;
import com.doubledimple.ociserver.controller.ApiController;
import com.doubledimple.ociserver.controller.MonitorApiController;
import com.doubledimple.ociserver.controller.SftpController;
import com.doubledimple.ociserver.service.impl.TenantServiceImpl;
import com.doubledimple.ociserver.service.oracle.impl.OciNetBootServiceImpl;
import com.doubledimple.ociserver.utils.oracle.OciCliUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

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
    void unauthenticatedMonitorAndLegacyMetricsReportEndpointsAreRemoved() {
        boolean hasReportMetrics = Arrays.stream(ApiController.class.getDeclaredMethods())
                .map(Method::getName)
                .anyMatch("reportMetrics"::equals);
        assertFalse(hasReportMetrics, "Legacy /api/metrics/reportMetrics endpoint must be removed");

        boolean hasMonitorReport = Arrays.stream(MonitorApiController.class.getDeclaredMethods())
                .map(Method::getName)
                .anyMatch(name -> "receiveReport".equals(name) || "downloadScript".equals(name));
        assertFalse(hasMonitorReport, "Unauthenticated /api/monitor/report and /download endpoints must be removed");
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
}
