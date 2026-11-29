package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.ociserver.service.nginx.runtime.HostNginxRuntime;
import com.doubledimple.ociserver.service.nginx.support.DomainMatcher;
import com.doubledimple.ociserver.service.nginx.support.SshaPassword;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class NginxSupportTest {

    @Test
    void domainMatcherHandlesExactWildcardAndApex() {
        assertTrue(DomainMatcher.covers("example.com", "example.com"));
        assertTrue(DomainMatcher.covers("*.example.com", "api.example.com"));
        assertFalse(DomainMatcher.covers("*.example.com", "example.com"), "通配符不覆盖裸域");
        assertFalse(DomainMatcher.covers("*.example.com", "a.b.example.com"), "通配符只覆盖一级子域名");
        assertTrue(DomainMatcher.coversAny(Arrays.asList("example.com", "*.example.com"), "example.com"));
        assertTrue(DomainMatcher.coversAny(Arrays.asList("example.com", "*.example.com"), "www.example.com"));
    }

    @Test
    void nginxErrorParserExtractsFileLineAndMessage() {
        String output = "nginx: [emerg] unknown directive \"foo\" in /etc/nginx/oci/sites/site-1.conf:12\n"
                + "nginx: configuration file /etc/nginx/oci/nginx.conf test failed";
        NginxErrorParser.ErrorLine line = NginxErrorParser.parse(output);
        assertNotNull(line);
        assertEquals("/etc/nginx/oci/sites/site-1.conf", line.getFile());
        assertEquals(Integer.valueOf(12), line.getLine());
        assertEquals("unknown directive \"foo\"", line.getMessage());

        String noLoc = "2026/11/21 10:00:00 [emerg] 1#1: bind() to 0.0.0.0:80 failed (98: Address already in use)";
        NginxErrorParser.ErrorLine fallback = NginxErrorParser.parse(noLoc);
        assertNotNull(fallback);
        assertNull(fallback.getFile());
        assertTrue(fallback.getMessage().contains("Address already in use"));
    }

    @Test
    void hostIncludeInsertionIsIdempotentAndSkipsComments() {
        String original = "# http { commented out\n"
                + "worker_processes auto;\n"
                + "http {\n"
                + "    include mime.types;\n"
                + "}\n";

        String once = HostNginxRuntime.insertHttpInclude(original, "/opt/oci/data/nginx/oci-http.conf");
        assertTrue(once.contains("http {\n    include /opt/oci/data/nginx/oci-http.conf; # oci-start managed\n"));
        assertFalse(once.startsWith("# http {\n    include"));

        String twice = HostNginxRuntime.insertHttpInclude(once, "/opt/oci/data/nginx/oci-http.conf");
        assertEquals(once, twice, "重复插入 http include 必须幂等");

        String withStream = HostNginxRuntime.insertStreamInclude(twice, "/opt/oci/data/nginx/oci-stream.conf");
        assertTrue(withStream.contains("include /opt/oci/data/nginx/oci-stream.conf; # oci-start managed stream"));
        String withStreamTwice = HostNginxRuntime.insertStreamInclude(withStream, "/opt/oci/data/nginx/oci-stream.conf");
        assertEquals(withStream, withStreamTwice, "重复插入 stream include 必须幂等");
    }

    @Test
    void hostVersionOutputParsingDetectsNginxOpenRestyAndStream() {
        String openresty = "nginx version: openresty/1.25.3.2\n"
                + "configure arguments: --conf-path=/usr/local/openresty/nginx/conf/nginx.conf --with-stream";
        HostNginxRuntime.ParsedVersion pv = HostNginxRuntime.parseVersionOutput(openresty, "/usr/local/openresty/bin/openresty");
        assertEquals("openresty", pv.flavor);
        assertEquals("1.25.3", pv.version);
        assertEquals("/usr/local/openresty/nginx/conf/nginx.conf", pv.confPath);
        assertTrue(pv.streamStatic);
        assertFalse(pv.streamDynamic);

        String debian = "nginx version: nginx/1.26.2 (Ubuntu)\nconfigure arguments: --conf-path=/etc/nginx/nginx.conf --with-stream=dynamic";
        HostNginxRuntime.ParsedVersion dv = HostNginxRuntime.parseVersionOutput(debian, "/usr/sbin/nginx");
        assertEquals("nginx", dv.flavor);
        assertEquals("1.26.2", dv.version);
        assertFalse(dv.streamStatic);
        assertTrue(dv.streamDynamic);
    }

    @Test
    void sshaPasswordHashesAndVerifiesCorrectly() {
        String hash = SshaPassword.hash("s3cr3t!pass");
        assertTrue(hash.startsWith("{SSHA}"));
        assertTrue(SshaPassword.matches("s3cr3t!pass", hash));
        assertFalse(SshaPassword.matches("wrong-pass", hash));
    }

    @Test
    void legacyCustomConfigMigrationParsesJsonTargetsAndPlainText() {
        ProxyConfig jsonLegacy = new ProxyConfig();
        jsonLegacy.setEnableSsl(true);
        jsonLegacy.setCustomConfig("{\"httpToHttps\":true,\"listenPort\":8443,\"redirectPort\":8080,"
                + "\"targets\":[{\"path\":\"/\",\"url\":\"http://127.0.0.1:3000\"},"
                + "{\"path\":\"/ws\",\"url\":\"http://127.0.0.1:3001\",\"websocket\":true,\"host\":\"ws.local\"}]}");
        NginxSiteMapper.LegacyCustom parsed = NginxSiteMapper.parseLegacyCustomConfig(jsonLegacy);
        assertEquals(Boolean.TRUE, parsed.forceHttps);
        assertEquals(Integer.valueOf(8443), parsed.httpsPort);
        assertEquals(Integer.valueOf(8080), parsed.listenPort);
        assertEquals(1, parsed.locations.size());
        assertEquals("/ws", parsed.locations.get(0).getPath());
        assertTrue(parsed.locations.get(0).isWebsocket());
        assertEquals("ws.local", parsed.locations.get(0).getHostHeader());

        ProxyConfig plainLegacy = new ProxyConfig();
        plainLegacy.setCustomConfig("add_header X-Test 1;");
        NginxSiteMapper.LegacyCustom plain = NginxSiteMapper.parseLegacyCustomConfig(plainLegacy);
        assertEquals("add_header X-Test 1;", plain.extraConfig);
        assertTrue(plain.locations.isEmpty());
    }

    @Test
    void cloudflareLongestZoneMatchingHandlesMultiLevelTlds() {
        CloudflareEdgeClient.ZoneInfo z1 = new CloudflareEdgeClient.ZoneInfo("z1", "co.uk", "active");
        CloudflareEdgeClient.ZoneInfo z2 = new CloudflareEdgeClient.ZoneInfo("z2", "example.co.uk", "active");
        CloudflareEdgeClient.ZoneInfo matched = CloudflareEdgeClient.matchLongestZone(
                Arrays.asList(z1, z2), "api.example.co.uk");
        assertNotNull(matched);
        assertEquals("z2", matched.getId());
    }
}
