package com.doubledimple.ociserver.service.nginx.render;

import com.doubledimple.ociserver.service.nginx.model.GlobalSettings;
import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import com.doubledimple.ociserver.service.nginx.model.StoredBasicAuth;
import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 纯函数式 Nginx 配置渲染器：输入上下文、站点与 Stream 规格，输出托管目录内全部文件内容。
 * 不访问数据库或磁盘，便于完整单元测试与抽屉实时预览。
 */
@Component
public class NginxConfigRenderer {

    public static final List<String> DEFAULT_CF_IP_RANGES = Collections.unmodifiableList(Arrays.asList(
            "103.21.244.0/22",
            "103.22.200.0/22",
            "103.31.4.0/22",
            "104.16.0.0/13",
            "104.24.0.0/14",
            "108.162.192.0/18",
            "131.0.72.0/22",
            "141.101.64.0/18",
            "162.158.0.0/15",
            "172.64.0.0/13",
            "173.245.48.0/20",
            "188.114.96.0/20",
            "190.93.240.0/20",
            "197.234.240.0/22",
            "198.41.128.0/17",
            "2400:cb00::/32",
            "2405:8100::/32",
            "2405:b500::/32",
            "2606:4700::/32",
            "2803:f800::/32",
            "2a06:98c0::/29",
            "2c0f:f248::/32"
    ));

    private static final String HEADER = "# Managed by oci-start. Do not edit manually.\n";

    public RenderResult render(RenderContext ctx, List<SiteSpec> sites, List<StreamSpec> streams) {
        RenderResult result = new RenderResult();
        String root = normalizeRoot(ctx.getRoot());
        GlobalSettings global = ctx.getGlobal() != null ? ctx.getGlobal() : new GlobalSettings();

        boolean streamUses80 = false;
        boolean streamUses443 = false;
        boolean hasEnabledStreams = false;
        if (streams != null) {
            for (StreamSpec stream : streams) {
                if (stream == null || !stream.isEnabled() || stream.getServers() == null || stream.getServers().isEmpty()) {
                    continue;
                }
                hasEnabledStreams = true;
                if (!StreamSpec.UDP.equalsIgnoreCase(stream.getProtocol())) {
                    if (stream.getListenPort() == 80) {
                        streamUses80 = true;
                    } else if (stream.getListenPort() == 443) {
                        streamUses443 = true;
                    }
                }
                result.getFiles().put("streams/stream-" + stream.getId() + ".conf", renderStream(stream));
            }
        }

        if (ctx.isDocker()) {
            result.getFiles().put("nginx.conf", renderDockerMainConf(ctx, root, streamUses80, streamUses443));
        }

        result.getFiles().put("oci-http.conf", renderHttpConf(ctx, root, global));
        result.getFiles().put("snippets/cf-realip.conf", renderCfRealIp(global));

        if (sites != null) {
            for (SiteSpec site : sites) {
                if (site == null || !site.isEnabled()) {
                    continue;
                }
                String htpasswd = buildHtpasswd(site);
                boolean hasAuth = htpasswd != null;
                if (hasAuth) {
                    result.getFiles().put("auth/site-" + site.getId() + ".htpasswd", htpasswd);
                }
                String conf = renderSiteInternal(ctx, root, site, hasAuth, result.getWarnings());
                result.getFiles().put("sites/site-" + site.getId() + ".conf", conf);
            }
        }

        if (ctx.isIncludeStream() || hasEnabledStreams) {
            result.getFiles().put("oci-stream.conf", renderStreamConf(root));
        }

        return result;
    }

    /** 预览单个站点配置（即使 enabled=false 也输出渲染内容） */
    public String renderSitePreview(RenderContext ctx, SiteSpec site) {
        String root = normalizeRoot(ctx.getRoot());
        boolean hasAuth = site.isBasicAuthEnabled() && site.getAuthUsers() != null && !site.getAuthUsers().isEmpty();
        return renderSiteInternal(ctx, root, site, hasAuth, new ArrayList<String>());
    }

    private String renderDockerMainConf(RenderContext ctx, String root, boolean streamUses80, boolean streamUses443) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        sb.append("worker_processes auto;\n");
        sb.append("pid /var/run/nginx.pid;\n");
        sb.append("error_log ").append(root).append("/logs/error.log warn;\n\n");
        sb.append("events {\n");
        sb.append("    worker_connections 2048;\n");
        sb.append("}\n\n");
        sb.append("http {\n");
        sb.append("    include /etc/nginx/mime.types;\n");
        sb.append("    default_type application/octet-stream;\n");
        sb.append("    sendfile on;\n");
        sb.append("    tcp_nopush on;\n");
        sb.append("    keepalive_timeout 65;\n\n");
        sb.append("    include ").append(root).append("/oci-http.conf;\n");
        sb.append("    access_log ").append(root).append("/logs/access.log oci_main;\n");
        if (!streamUses80) {
            sb.append("\n    server {\n");
            sb.append("        listen 80 default_server;\n");
            sb.append("        server_name _;\n");
            sb.append("        return 444;\n");
            sb.append("    }\n");
        }
        if (!streamUses443) {
            sb.append("\n    server {\n");
            sb.append("        listen 443 ssl default_server;\n");
            sb.append("        server_name _;\n");
            sb.append("        ssl_reject_handshake on;\n");
            sb.append("    }\n");
        }
        sb.append("}\n");
        if (ctx.isIncludeStream()) {
            sb.append("\ninclude ").append(root).append("/oci-stream.conf;\n");
        }
        return sb.toString();
    }

    private String renderHttpConf(RenderContext ctx, String root, GlobalSettings global) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        sb.append("log_format oci_main '$remote_addr - $remote_user [$time_local] \"$request\" '\n");
        sb.append("                    '$status $body_bytes_sent \"$http_referer\" '\n");
        sb.append("                    '\"$http_user_agent\" \"$http_x_forwarded_for\"';\n\n");
        sb.append("map $http_upgrade $oci_connection_upgrade {\n");
        sb.append("    default upgrade;\n");
        sb.append("    '' close;\n");
        sb.append("}\n");
        // DOCKER 模式独占 nginx.conf，可在 http 级写全局指令；
        // HOST 模式与宿主机已有 nginx.conf 共存，gzip / client_max_body_size / server_tokens / deny
        // 放进各个托管 server {} 块，避免与宿主机主配置重复导致 nginx -t 报错或影响其他站点。
        if (ctx.isDocker()) {
            sb.append("\n");
            appendGzipDirectives(sb, global, "");
            String maxBody = (global.getMaxBodySize() != null && !global.getMaxBodySize().trim().isEmpty())
                    ? global.getMaxBodySize().trim() : "50m";
            sb.append("client_max_body_size ").append(maxBody).append(";\n");
            sb.append("server_tokens ").append(global.isServerTokens() ? "on" : "off").append(";\n");
            if (global.getIpDeny() != null && !global.getIpDeny().isEmpty()) {
                sb.append("\n# Global IP deny list\n");
                for (String ip : global.getIpDeny()) {
                    if (ip != null && !ip.trim().isEmpty()) {
                        sb.append("deny ").append(ip.trim()).append(";\n");
                    }
                }
            }
        }
        sb.append("\ninclude ").append(root).append("/sites/*.conf;\n");
        return sb.toString();
    }

    private void appendGzipDirectives(StringBuilder sb, GlobalSettings global, String indent) {
        if (global.isGzip()) {
            sb.append(indent).append("gzip on;\n");
            sb.append(indent).append("gzip_vary on;\n");
            sb.append(indent).append("gzip_proxied any;\n");
            sb.append(indent).append("gzip_comp_level 6;\n");
            sb.append(indent).append("gzip_types text/plain text/css application/json application/javascript text/xml application/xml application/xml+rss text/javascript;\n");
        } else {
            sb.append(indent).append("gzip off;\n");
        }
    }

    private String renderCfRealIp(GlobalSettings global) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        List<String> ranges = (global.getCfIpRanges() != null && !global.getCfIpRanges().isEmpty())
                ? global.getCfIpRanges() : DEFAULT_CF_IP_RANGES;
        for (String cidr : ranges) {
            if (cidr != null && !cidr.trim().isEmpty()) {
                sb.append("set_real_ip_from ").append(cidr.trim()).append(";\n");
            }
        }
        sb.append("real_ip_header CF-Connecting-IP;\n");
        sb.append("real_ip_recursive on;\n");
        return sb.toString();
    }

    private String renderSiteInternal(RenderContext ctx, String root, SiteSpec site, boolean hasAuth, List<String> warnings) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        sb.append("# Site #").append(site.getId()).append(" (").append(site.getDomain()).append(")\n");

        String type = site.getSiteType() == null || site.getSiteType().trim().isEmpty()
                ? SiteSpec.PROXY : site.getSiteType().trim().toUpperCase();
        String serverNames = buildServerNames(site);
        int listenPort = site.getListenPort() > 0 ? site.getListenPort() : 80;
        int httpsPort = site.getHttpsPort() > 0 ? site.getHttpsPort() : 443;

        boolean httpsActive = site.isHttpsEnabled() && site.isCertReady() && site.getCertificateId() != null;
        if (site.isHttpsEnabled() && !httpsActive) {
            warnings.add("站点 " + site.getDomain() + " 已启用 HTTPS 但证书未就绪，已暂按 HTTP 渲染");
        }

        LoadBalance lb = site.getLoadBalance();
        boolean useLb = SiteSpec.PROXY.equals(type)
                && lb != null && lb.isEnabled()
                && lb.getServers() != null && !lb.getServers().isEmpty();
        if (useLb) {
            sb.append("\n");
            appendHttpUpstream(sb, "oci_site_" + site.getId(), lb);
        }

        if (httpsActive && site.isForceHttps()) {
            sb.append("\nserver {\n");
            sb.append("    listen ").append(listenPort).append(";\n");
            sb.append("    server_name ").append(serverNames).append(";\n");
            if (httpsPort == 443) {
                sb.append("    return 301 https://$host$request_uri;\n");
            } else {
                sb.append("    return 301 https://$host:").append(httpsPort).append("$request_uri;\n");
            }
            sb.append("}\n");
        }

        sb.append("\nserver {\n");
        if (httpsActive) {
            if (!site.isForceHttps() && listenPort != httpsPort) {
                sb.append("    listen ").append(listenPort).append(";\n");
            }
            if (isVersionAtLeast(ctx.getVersion(), 1, 25, 1)) {
                sb.append("    listen ").append(httpsPort).append(" ssl;\n");
                sb.append("    http2 on;\n");
            } else {
                sb.append("    listen ").append(httpsPort).append(" ssl http2;\n");
            }
        } else {
            sb.append("    listen ").append(listenPort).append(";\n");
        }
        sb.append("    server_name ").append(serverNames).append(";\n");

        sb.append("    access_log ").append(root).append("/logs/site-").append(site.getId()).append(".access.log oci_main;\n");
        sb.append("    error_log ").append(root).append("/logs/site-").append(site.getId()).append(".error.log warn;\n");

        if (httpsActive) {
            sb.append("\n");
            sb.append("    ssl_certificate ").append(root).append("/ssl/").append(site.getCertificateId()).append("/fullchain.pem;\n");
            sb.append("    ssl_certificate_key ").append(root).append("/ssl/").append(site.getCertificateId()).append("/privkey.pem;\n");
            sb.append("    ssl_protocols TLSv1.2 TLSv1.3;\n");
            sb.append("    ssl_ciphers ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305;\n");
            sb.append("    ssl_prefer_server_ciphers off;\n");
            sb.append("    ssl_session_cache shared:OCI_SSL:10m;\n");
            sb.append("    ssl_session_timeout 10m;\n");
            if (site.isHsts()) {
                sb.append("    add_header Strict-Transport-Security \"max-age=31536000; includeSubDomains\" always;\n");
            }
        }

        if (site.isCfRealIp()) {
            sb.append("    include ").append(root).append("/snippets/cf-realip.conf;\n");
        }

        GlobalSettings global = ctx.getGlobal() != null ? ctx.getGlobal() : new GlobalSettings();
        if (!ctx.isDocker()) {
            appendGzipDirectives(sb, global, "    ");
            sb.append("    server_tokens ").append(global.isServerTokens() ? "on" : "off").append(";\n");
            String effectiveMaxBody = (site.getMaxBodySize() != null && !site.getMaxBodySize().trim().isEmpty())
                    ? site.getMaxBodySize().trim()
                    : ((global.getMaxBodySize() != null && !global.getMaxBodySize().trim().isEmpty())
                            ? global.getMaxBodySize().trim() : "50m");
            sb.append("    client_max_body_size ").append(effectiveMaxBody).append(";\n");
        } else if (site.getMaxBodySize() != null && !site.getMaxBodySize().trim().isEmpty()) {
            sb.append("    client_max_body_size ").append(site.getMaxBodySize().trim()).append(";\n");
        }

        List<String> mergedDeny = mergeGlobalAndSiteDeny(global.getIpDeny(), site.getIpDeny());
        appendAccessControl(sb, mergedDeny, site.getIpAllow());

        if (hasAuth) {
            String realm = (site.getBasicAuthRealm() != null && !site.getBasicAuthRealm().trim().isEmpty())
                    ? site.getBasicAuthRealm().trim() : "Restricted";
            sb.append("    auth_basic \"").append(realm).append("\";\n");
            sb.append("    auth_basic_user_file ").append(ctx.effectiveAuthRoot()).append("/site-").append(site.getId()).append(".htpasswd;\n");
        }

        sb.append("\n");
        if (SiteSpec.STATIC.equals(type)) {
            appendStaticBody(sb, site);
        } else if (SiteSpec.REDIRECT.equals(type)) {
            appendRedirectBody(sb, site);
        } else {
            appendProxyBody(sb, site, useLb, lb);
        }

        if (site.getExtraConfig() != null && !site.getExtraConfig().trim().isEmpty()) {
            sb.append("\n    # Extra directives\n");
            for (String line : site.getExtraConfig().split("\\r?\\n")) {
                if (line.trim().isEmpty()) {
                    sb.append("\n");
                } else {
                    sb.append("    ").append(line).append("\n");
                }
            }
        }

        sb.append("}\n");
        return sb.toString();
    }

    private void appendHttpUpstream(StringBuilder sb, String name, LoadBalance lb) {
        sb.append("upstream ").append(name).append(" {\n");
        String method = lb.getMethod() == null ? "ROUND_ROBIN" : lb.getMethod().trim().toUpperCase();
        if ("LEAST_CONN".equals(method)) {
            sb.append("    least_conn;\n");
        } else if ("IP_HASH".equals(method)) {
            sb.append("    ip_hash;\n");
        }
        for (UpstreamServer server : lb.getServers()) {
            appendUpstreamServer(sb, server);
        }
        if (lb.getKeepalive() != null && lb.getKeepalive() > 0) {
            sb.append("    keepalive ").append(lb.getKeepalive()).append(";\n");
        }
        sb.append("}\n");
    }

    private void appendUpstreamServer(StringBuilder sb, UpstreamServer s) {
        sb.append("    server ").append(s.getAddress().trim());
        if (s.getWeight() != null && s.getWeight() > 0 && s.getWeight() != 1) {
            sb.append(" weight=").append(s.getWeight());
        }
        if (s.getMaxFails() != null && s.getMaxFails() >= 0) {
            sb.append(" max_fails=").append(s.getMaxFails());
        }
        if (s.getFailTimeout() != null && s.getFailTimeout() > 0) {
            sb.append(" fail_timeout=").append(s.getFailTimeout()).append("s");
        }
        if (s.isBackup()) {
            sb.append(" backup");
        }
        if (s.isDown()) {
            sb.append(" down");
        }
        sb.append(";\n");
    }

    private List<String> mergeGlobalAndSiteDeny(List<String> globalDeny, List<String> siteDeny) {
        List<String> out = new ArrayList<String>();
        if (globalDeny != null) {
            for (String ip : globalDeny) {
                if (ip != null && !ip.trim().isEmpty() && !out.contains(ip.trim())) {
                    out.add(ip.trim());
                }
            }
        }
        if (siteDeny != null) {
            for (String ip : siteDeny) {
                if (ip != null && !ip.trim().isEmpty() && !out.contains(ip.trim())) {
                    out.add(ip.trim());
                }
            }
        }
        return out;
    }

    private void appendAccessControl(StringBuilder sb, List<String> ipDeny, List<String> ipAllow) {
        boolean hasDeny = ipDeny != null && !ipDeny.isEmpty();
        boolean hasAllow = ipAllow != null && !ipAllow.isEmpty();
        if (!hasDeny && !hasAllow) {
            return;
        }
        if (hasDeny) {
            for (String ip : ipDeny) {
                if (ip != null && !ip.trim().isEmpty()) {
                    sb.append("    deny ").append(ip.trim()).append(";\n");
                }
            }
        }
        if (hasAllow) {
            for (String ip : ipAllow) {
                if (ip != null && !ip.trim().isEmpty()) {
                    sb.append("    allow ").append(ip.trim()).append(";\n");
                }
            }
            sb.append("    deny all;\n");
        }
    }

    private void appendProxyBody(StringBuilder sb, SiteSpec site, boolean useLb, LoadBalance lb) {
        String proxyPass = resolveProxyPass(site, useLb);
        boolean useKeepalive = useLb && lb.getKeepalive() != null && lb.getKeepalive() > 0;
        String rootHostHeader = (site.getHostHeader() != null && !site.getHostHeader().trim().isEmpty())
                ? site.getHostHeader().trim() : "$host";

        appendProxyLocation(sb, "/", proxyPass, rootHostHeader, site.isWebsocket(), useKeepalive, site.getProxyTimeout());

        if (site.getLocations() != null) {
            for (SiteLocation loc : site.getLocations()) {
                if (loc == null || loc.getPath() == null || loc.getPath().trim().isEmpty()
                        || "/".equals(loc.getPath().trim()) || loc.getTargetUrl() == null) {
                    continue;
                }
                sb.append("\n");
                String locHost = (loc.getHostHeader() != null && !loc.getHostHeader().trim().isEmpty())
                        ? loc.getHostHeader().trim() : "$host";
                appendProxyLocation(sb, loc.getPath().trim(), loc.getTargetUrl().trim(), locHost,
                        loc.isWebsocket(), false, site.getProxyTimeout());
            }
        }
    }

    private void appendProxyLocation(StringBuilder sb, String path, String proxyPass, String hostHeader,
                                     boolean websocket, boolean keepalive, Integer proxyTimeout) {
        sb.append("    location ").append(path).append(" {\n");
        sb.append("        proxy_pass ").append(proxyPass).append(";\n");
        sb.append("        proxy_set_header Host ").append(hostHeader).append(";\n");
        sb.append("        proxy_set_header X-Real-IP $remote_addr;\n");
        sb.append("        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n");
        sb.append("        proxy_set_header X-Forwarded-Proto $scheme;\n");
        if (proxyTimeout != null && proxyTimeout > 0) {
            sb.append("        proxy_connect_timeout ").append(proxyTimeout).append("s;\n");
            sb.append("        proxy_read_timeout ").append(proxyTimeout).append("s;\n");
            sb.append("        proxy_send_timeout ").append(proxyTimeout).append("s;\n");
        }
        if (websocket) {
            sb.append("        proxy_http_version 1.1;\n");
            sb.append("        proxy_set_header Upgrade $http_upgrade;\n");
            sb.append("        proxy_set_header Connection $oci_connection_upgrade;\n");
        } else if (keepalive) {
            sb.append("        proxy_http_version 1.1;\n");
            sb.append("        proxy_set_header Connection \"\";\n");
        }
        sb.append("    }\n");
    }

    private void appendStaticBody(StringBuilder sb, SiteSpec site) {
        String staticRoot = site.getStaticRoot() != null ? site.getStaticRoot().trim() : "";
        String staticIndex = (site.getStaticIndex() != null && !site.getStaticIndex().trim().isEmpty())
                ? site.getStaticIndex().trim() : "index.html index.htm";
        sb.append("    root ").append(staticRoot).append(";\n");
        sb.append("    index ").append(staticIndex).append(";\n\n");
        sb.append("    location / {\n");
        if (site.isSpaFallback()) {
            sb.append("        try_files $uri $uri/ /index.html;\n");
        } else {
            sb.append("        try_files $uri $uri/ =404;\n");
        }
        sb.append("    }\n");
    }

    private void appendRedirectBody(StringBuilder sb, SiteSpec site) {
        int code = site.getRedirectCode() > 0 ? site.getRedirectCode() : 301;
        String target = site.getRedirectUrl() == null ? "" : site.getRedirectUrl().trim();
        if (site.isRedirectKeepPath()) {
            while (target.endsWith("/")) {
                target = target.substring(0, target.length() - 1);
            }
            target = target + "$request_uri";
        }
        sb.append("    return ").append(code).append(" ").append(target).append(";\n");
    }

    private String renderStreamConf(String root) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        sb.append("stream {\n");
        sb.append("    log_format oci_stream '$remote_addr [$time_local] $protocol $status '\n");
        sb.append("                          '$bytes_sent $bytes_received $session_time \"$upstream_addr\"';\n");
        sb.append("    access_log ").append(root).append("/logs/stream.log oci_stream;\n");
        sb.append("    include ").append(root).append("/streams/*.conf;\n");
        sb.append("}\n");
        return sb.toString();
    }

    private String renderStream(StreamSpec stream) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER);
        sb.append("# Stream #").append(stream.getId()).append("\n");
        String upstreamName = "oci_stream_" + stream.getId();

        sb.append("upstream ").append(upstreamName).append(" {\n");
        String method = stream.getMethod() == null ? "ROUND_ROBIN" : stream.getMethod().trim().toUpperCase();
        if ("LEAST_CONN".equals(method)) {
            sb.append("    least_conn;\n");
        } else if ("IP_HASH".equals(method)) {
            sb.append("    hash $remote_addr consistent;\n");
        }
        for (UpstreamServer server : stream.getServers()) {
            appendUpstreamServer(sb, server);
        }
        sb.append("}\n\n");

        sb.append("server {\n");
        String proto = stream.getProtocol() == null ? StreamSpec.TCP : stream.getProtocol().trim().toUpperCase();
        if (StreamSpec.UDP.equals(proto)) {
            sb.append("    listen ").append(stream.getListenPort()).append(" udp;\n");
        } else if (StreamSpec.TCP_UDP.equals(proto)) {
            sb.append("    listen ").append(stream.getListenPort()).append(";\n");
            sb.append("    listen ").append(stream.getListenPort()).append(" udp;\n");
        } else {
            sb.append("    listen ").append(stream.getListenPort()).append(";\n");
        }
        int connectTimeout = stream.getConnectTimeout() > 0 ? stream.getConnectTimeout() : 10;
        int proxyTimeout = stream.getProxyTimeout() > 0 ? stream.getProxyTimeout() : 600;
        sb.append("    proxy_connect_timeout ").append(connectTimeout).append("s;\n");
        sb.append("    proxy_timeout ").append(proxyTimeout).append("s;\n");
        appendAccessControl(sb, stream.getIpDeny(), stream.getIpAllow());
        sb.append("    proxy_pass ").append(upstreamName).append(";\n");
        sb.append("}\n");
        return sb.toString();
    }

    private String resolveProxyPass(SiteSpec site, boolean useLb) {
        String raw = site.getTargetUrl() == null ? "" : site.getTargetUrl().trim();
        if (!useLb) {
            return raw;
        }
        String scheme = "http";
        String path = "";
        if (!raw.isEmpty()) {
            try {
                URI uri = URI.create(raw);
                if (uri.getScheme() != null && !uri.getScheme().isEmpty()) {
                    scheme = uri.getScheme().toLowerCase();
                }
                if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
                    path = uri.getRawPath();
                }
            } catch (Exception ignore) {
                // fallback http://oci_site_<id>
            }
        }
        return scheme + "://oci_site_" + site.getId() + path;
    }

    private String buildServerNames(SiteSpec site) {
        StringBuilder sb = new StringBuilder();
        if (site.getDomain() != null) {
            sb.append(site.getDomain().trim());
        }
        if (site.getAliases() != null) {
            for (String alias : site.getAliases()) {
                if (alias != null && !alias.trim().isEmpty() && !alias.trim().equalsIgnoreCase(site.getDomain())) {
                    sb.append(" ").append(alias.trim());
                }
            }
        }
        return sb.toString();
    }

    private String buildHtpasswd(SiteSpec site) {
        if (!site.isBasicAuthEnabled() || site.getAuthUsers() == null || site.getAuthUsers().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (StoredBasicAuth.User user : site.getAuthUsers()) {
            if (user == null || user.getUsername() == null || user.getUsername().trim().isEmpty()
                    || user.getHash() == null || user.getHash().trim().isEmpty()) {
                continue;
            }
            sb.append(user.getUsername().trim()).append(":").append(user.getHash().trim()).append("\n");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String normalizeRoot(String root) {
        if (root == null) {
            return "";
        }
        String r = root.trim();
        while (r.length() > 1 && r.endsWith("/")) {
            r = r.substring(0, r.length() - 1);
        }
        return r;
    }

    public static boolean isVersionAtLeast(String version, int major, int minor, int patch) {
        if (version == null || version.trim().isEmpty()) {
            return false;
        }
        String[] parts = version.trim().split("[^0-9]+");
        int[] v = new int[]{0, 0, 0};
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            if (!parts[i].isEmpty()) {
                try {
                    v[i] = Integer.parseInt(parts[i]);
                } catch (NumberFormatException ignore) {
                    return false;
                }
            }
        }
        if (v[0] != major) {
            return v[0] > major;
        }
        if (v[1] != minor) {
            return v[1] > minor;
        }
        return v[2] >= patch;
    }
}
