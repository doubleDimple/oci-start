package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.ociserver.service.nginx.model.GlobalSettings;
import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import com.doubledimple.ociserver.service.nginx.model.StoredBasicAuth;
import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import com.doubledimple.ociserver.service.nginx.render.NginxConfigRenderer;
import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.render.RenderResult;
import com.doubledimple.ociserver.service.nginx.render.SiteSpec;
import com.doubledimple.ociserver.service.nginx.render.StreamSpec;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class NginxConfigRendererTest {

    private final NginxConfigRenderer renderer = new NginxConfigRenderer();

    @Test
    void rendersHttpProxyAndGlobalDeny() {
        RenderContext ctx = new RenderContext();
        ctx.setMode(RenderContext.HOST);
        ctx.setRoot("/opt/oci-start/data/nginx");
        ctx.setVersion("1.24.0");
        GlobalSettings g = new GlobalSettings();
        g.setGzip(true);
        g.setMaxBodySize("100m");
        g.setServerTokens(false);
        g.setIpDeny(Arrays.asList("203.0.113.5", "198.51.100.0/24"));
        ctx.setGlobal(g);

        SiteSpec site = new SiteSpec();
        site.setId(1L);
        site.setDomain("app.example.com");
        site.setAliases(Collections.singletonList("www.app.example.com"));
        site.setTargetUrl("http://127.0.0.1:3000");
        site.setWebsocket(true);
        site.setProxyTimeout(120);
        site.setCfRealIp(true);
        site.setMaxBodySize("20m");

        SiteLocation api = new SiteLocation();
        api.setPath("/api/");
        api.setTargetUrl("http://127.0.0.1:4000/");
        api.setHostHeader("api.internal");
        site.setLocations(Collections.singletonList(api));

        RenderResult res = renderer.render(ctx, Collections.singletonList(site), Collections.<StreamSpec>emptyList());
        assertFalse(res.getFiles().containsKey("nginx.conf"), "HOST 模式不生成 nginx.conf");

        String httpConf = res.getFiles().get("oci-http.conf");
        assertNotNull(httpConf);
        // HOST 模式为与宿主机 nginx.conf 共存，oci-http.conf 不写 gzip / client_max_body_size / server_tokens / deny
        assertFalse(httpConf.contains("gzip on;"), "HOST oci-http.conf 不应写 gzip 避免与宿主机重复");
        assertFalse(httpConf.contains("client_max_body_size"), "HOST oci-http.conf 不应写 client_max_body_size");
        assertFalse(httpConf.contains("server_tokens"), "HOST oci-http.conf 不应写 server_tokens");
        assertFalse(httpConf.contains("deny 203.0.113.5;"), "HOST oci-http.conf 不应污染宿主机其他站点");
        assertTrue(httpConf.contains("include /opt/oci-start/data/nginx/sites/*.conf;"));

        String siteConf = res.getFiles().get("sites/site-1.conf");
        assertNotNull(siteConf);
        assertTrue(siteConf.contains("server_name app.example.com www.app.example.com;"));
        assertTrue(siteConf.contains("include /opt/oci-start/data/nginx/snippets/cf-realip.conf;"));
        assertTrue(siteConf.contains("gzip on;"));
        assertTrue(siteConf.contains("server_tokens off;"));
        assertTrue(siteConf.contains("client_max_body_size 20m;"));
        assertFalse(siteConf.contains("client_max_body_size 100m;"), "单站点上限应覆盖全局上限，不可重复");
        assertTrue(siteConf.contains("deny 203.0.113.5;"));
        assertTrue(siteConf.contains("deny 198.51.100.0/24;"));
        assertTrue(siteConf.contains("proxy_pass http://127.0.0.1:3000;"));
        assertTrue(siteConf.contains("proxy_connect_timeout 120s;"));
        assertTrue(siteConf.contains("proxy_set_header Upgrade $http_upgrade;"));
        assertTrue(siteConf.contains("proxy_set_header Connection $oci_connection_upgrade;"));
        assertTrue(siteConf.contains("location /api/ {"));
        assertTrue(siteConf.contains("proxy_set_header Host api.internal;"));

        // DOCKER 模式独占 nginx.conf，全局指令进入 oci-http.conf
        RenderContext dockerCtx = new RenderContext();
        dockerCtx.setMode(RenderContext.DOCKER);
        dockerCtx.setRoot("/etc/nginx/oci");
        dockerCtx.setVersion("1.26.2");
        dockerCtx.setGlobal(g);
        RenderResult dockerRes = renderer.render(dockerCtx, Collections.singletonList(site), Collections.<StreamSpec>emptyList());
        String dockerHttp = dockerRes.getFiles().get("oci-http.conf");
        assertTrue(dockerHttp.contains("gzip on;"));
        assertTrue(dockerHttp.contains("client_max_body_size 100m;"));
        assertTrue(dockerHttp.contains("server_tokens off;"));
        assertTrue(dockerHttp.contains("deny 203.0.113.5;"));
    }

    @Test
    void rendersHttpsWithVersionSpecificHttp2ForceHttpsAndHsts() {
        SiteSpec site = new SiteSpec();
        site.setId(2L);
        site.setDomain("secure.example.com");
        site.setTargetUrl("http://127.0.0.1:8080");
        site.setHttpsEnabled(true);
        site.setCertificateId(7L);
        site.setCertReady(true);
        site.setForceHttps(true);
        site.setHsts(true);

        // nginx < 1.25.1 -> listen 443 ssl http2;
        RenderContext oldCtx = new RenderContext();
        oldCtx.setMode(RenderContext.HOST);
        oldCtx.setRoot("/data/nginx");
        oldCtx.setVersion("1.24.0");
        String oldConf = renderer.render(oldCtx, Collections.singletonList(site), null).getFiles().get("sites/site-2.conf");
        assertTrue(oldConf.contains("listen 443 ssl http2;"));
        assertFalse(oldConf.contains("http2 on;"));
        assertTrue(oldConf.contains("return 301 https://$host$request_uri;"));
        assertTrue(oldConf.contains("Strict-Transport-Security"));
        assertTrue(oldConf.contains("ssl_certificate /data/nginx/ssl/7/fullchain.pem;"));

        // nginx >= 1.25.1 -> listen 443 ssl; http2 on;
        RenderContext newCtx = new RenderContext();
        newCtx.setMode(RenderContext.DOCKER);
        newCtx.setRoot("/etc/nginx/oci");
        newCtx.setVersion("1.26.2");
        RenderResult dockerRes = renderer.render(newCtx, Collections.singletonList(site), null);
        String newConf = dockerRes.getFiles().get("sites/site-2.conf");
        assertTrue(newConf.contains("listen 443 ssl;"));
        assertTrue(newConf.contains("http2 on;"));

        String mainConf = dockerRes.getFiles().get("nginx.conf");
        assertNotNull(mainConf);
        assertTrue(mainConf.contains("ssl_reject_handshake on;"));
        assertTrue(mainConf.contains("return 444;"));
        assertTrue(mainConf.contains("include /etc/nginx/oci/oci-http.conf;"));
        assertTrue(mainConf.contains("include /etc/nginx/oci/oci-stream.conf;"));
    }

    @Test
    void skipsHttpsSafelyWithWarningWhenCertNotReady() {
        RenderContext ctx = new RenderContext();
        ctx.setMode(RenderContext.HOST);
        ctx.setRoot("/data/nginx");

        SiteSpec site = new SiteSpec();
        site.setId(3L);
        site.setDomain("pending.example.com");
        site.setTargetUrl("http://127.0.0.1:8080");
        site.setHttpsEnabled(true);
        site.setCertificateId(9L);
        site.setCertReady(false);

        RenderResult res = renderer.render(ctx, Collections.singletonList(site), null);
        assertFalse(res.getWarnings().isEmpty());
        String conf = res.getFiles().get("sites/site-3.conf");
        assertFalse(conf.contains("ssl_certificate"));
        assertTrue(conf.contains("listen 80;"));
    }

    @Test
    void rendersStaticSpaRedirectLoadBalanceAndAccessControl() {
        RenderContext ctx = new RenderContext();
        ctx.setMode(RenderContext.HOST);
        ctx.setRoot("/data/nginx");

        // STATIC + SPA + Access Control + BasicAuth
        SiteSpec staticSite = new SiteSpec();
        staticSite.setId(10L);
        staticSite.setSiteType(SiteSpec.STATIC);
        staticSite.setDomain("docs.example.com");
        staticSite.setStaticRoot("/var/www/oci-start/site-10");
        staticSite.setStaticIndex("index.html index.htm");
        staticSite.setSpaFallback(true);
        staticSite.setIpDeny(Collections.singletonList("10.0.0.5"));
        staticSite.setIpAllow(Collections.singletonList("10.0.0.0/24"));
        staticSite.setBasicAuthEnabled(true);
        staticSite.setBasicAuthRealm("Admin Area");
        StoredBasicAuth.User user = new StoredBasicAuth.User();
        user.setUsername("admin");
        user.setHash("{SSHA}abc123==");
        staticSite.setAuthUsers(Collections.singletonList(user));

        // REDIRECT
        SiteSpec redirSite = new SiteSpec();
        redirSite.setId(11L);
        redirSite.setSiteType(SiteSpec.REDIRECT);
        redirSite.setDomain("old.example.com");
        redirSite.setRedirectUrl("https://new.example.com/");
        redirSite.setRedirectCode(308);
        redirSite.setRedirectKeepPath(true);

        // LOAD BALANCE + keepalive
        SiteSpec lbSite = new SiteSpec();
        lbSite.setId(12L);
        lbSite.setSiteType(SiteSpec.PROXY);
        lbSite.setDomain("lb.example.com");
        lbSite.setTargetUrl("http://127.0.0.1:8080/v1");
        LoadBalance lb = new LoadBalance();
        lb.setEnabled(true);
        lb.setMethod("LEAST_CONN");
        lb.setKeepalive(32);
        UpstreamServer s1 = new UpstreamServer();
        s1.setAddress("10.0.0.1:8080");
        s1.setWeight(3);
        s1.setMaxFails(2);
        s1.setFailTimeout(15);
        UpstreamServer s2 = new UpstreamServer();
        s2.setAddress("10.0.0.2:8080");
        s2.setWeight(1);
        s2.setBackup(true);
        lb.setServers(Arrays.asList(s1, s2));
        lbSite.setLoadBalance(lb);

        RenderResult res = renderer.render(ctx, Arrays.asList(staticSite, redirSite, lbSite), null);

        String staticConf = res.getFiles().get("sites/site-10.conf");
        assertTrue(staticConf.contains("root /var/www/oci-start/site-10;"));
        assertTrue(staticConf.contains("try_files $uri $uri/ /index.html;"));
        assertTrue(staticConf.indexOf("deny 10.0.0.5;") < staticConf.indexOf("allow 10.0.0.0/24;"));
        assertTrue(staticConf.indexOf("allow 10.0.0.0/24;") < staticConf.indexOf("deny all;"));
        assertTrue(staticConf.contains("auth_basic \"Admin Area\";"));
        assertTrue(staticConf.contains("auth_basic_user_file /data/nginx/auth/site-10.htpasswd;"));
        assertEquals("admin:{SSHA}abc123==\n", res.getFiles().get("auth/site-10.htpasswd"));

        String redirConf = res.getFiles().get("sites/site-11.conf");
        assertTrue(redirConf.contains("return 308 https://new.example.com$request_uri;"));

        String lbConf = res.getFiles().get("sites/site-12.conf");
        assertTrue(lbConf.contains("upstream oci_site_12 {"));
        assertTrue(lbConf.contains("least_conn;"));
        assertTrue(lbConf.contains("server 10.0.0.1:8080 weight=3 max_fails=2 fail_timeout=15s;"));
        assertTrue(lbConf.contains("server 10.0.0.2:8080 backup;"));
        assertTrue(lbConf.contains("keepalive 32;"));
        assertTrue(lbConf.contains("proxy_pass http://oci_site_12/v1;"));
        assertTrue(lbConf.contains("proxy_set_header Connection \"\";"));
    }

    @Test
    void rendersStreamsTcpUdpAndTcpUdpWithIpHash() {
        RenderContext ctx = new RenderContext();
        ctx.setMode(RenderContext.HOST);
        ctx.setRoot("/data/nginx");
        ctx.setIncludeStream(true);

        UpstreamServer backend = new UpstreamServer();
        backend.setAddress("10.0.1.10:5432");
        backend.setMaxFails(2);
        backend.setFailTimeout(10);

        StreamSpec tcpUdp = new StreamSpec();
        tcpUdp.setId(5L);
        tcpUdp.setProtocol(StreamSpec.TCP_UDP);
        tcpUdp.setListenPort(5353);
        tcpUdp.setMethod("IP_HASH");
        tcpUdp.setServers(Collections.singletonList(backend));
        tcpUdp.setConnectTimeout(5);
        tcpUdp.setProxyTimeout(300);
        tcpUdp.setIpAllow(Collections.singletonList("192.168.1.0/24"));

        StreamSpec udpOnly = new StreamSpec();
        udpOnly.setId(6L);
        udpOnly.setProtocol(StreamSpec.UDP);
        udpOnly.setListenPort(51820);
        udpOnly.setServers(Collections.singletonList(backend));

        RenderResult res = renderer.render(ctx, Collections.<SiteSpec>emptyList(), Arrays.asList(tcpUdp, udpOnly));
        String streamMain = res.getFiles().get("oci-stream.conf");
        assertNotNull(streamMain);
        assertTrue(streamMain.contains("include /data/nginx/streams/*.conf;"));

        String s5 = res.getFiles().get("streams/stream-5.conf");
        assertTrue(s5.contains("hash $remote_addr consistent;"));
        assertTrue(s5.contains("listen 5353;"));
        assertTrue(s5.contains("listen 5353 udp;"));
        assertTrue(s5.contains("proxy_connect_timeout 5s;"));
        assertTrue(s5.contains("proxy_timeout 300s;"));
        assertTrue(s5.contains("allow 192.168.1.0/24;"));
        assertTrue(s5.contains("deny all;"));
        assertTrue(s5.contains("proxy_pass oci_stream_5;"));

        String s6 = res.getFiles().get("streams/stream-6.conf");
        assertTrue(s6.contains("listen 51820 udp;"));
        assertFalse(s6.contains("listen 51820;"));

        // DOCKER 模式下若启用了 443 TCP Stream，nginx.conf 不生成冲突的 443 default_server
        RenderContext dockerCtx = new RenderContext();
        dockerCtx.setMode(RenderContext.DOCKER);
        dockerCtx.setRoot("/etc/nginx/oci");
        dockerCtx.setAuthRoot("/etc/nginx/oci/auth");
        dockerCtx.setIncludeStream(true);
        StreamSpec s443 = new StreamSpec();
        s443.setId(7L);
        s443.setProtocol(StreamSpec.TCP);
        s443.setListenPort(443);
        s443.setServers(Collections.singletonList(backend));
        RenderResult dRes = renderer.render(dockerCtx, Collections.<SiteSpec>emptyList(), Collections.singletonList(s443));
        String dMain = dRes.getFiles().get("nginx.conf");
        assertTrue(dMain.contains("listen 80 default_server;"));
        assertFalse(dMain.contains("listen 443 ssl default_server;"));
    }
}
