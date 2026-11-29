package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.ociserver.service.nginx.model.BasicAuth;
import com.doubledimple.ociserver.service.nginx.model.BasicAuthUser;
import com.doubledimple.ociserver.service.nginx.model.CertificateBrief;
import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import com.doubledimple.ociserver.service.nginx.model.SiteView;
import com.doubledimple.ociserver.service.nginx.model.StoredBasicAuth;
import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.render.SiteSpec;
import com.doubledimple.ociserver.service.nginx.support.NginxJson;
import com.doubledimple.ociserver.service.nginx.support.NginxTimes;
import com.fasterxml.jackson.core.type.TypeReference;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * ProxyConfig / SslCertificate <-> SiteView / SiteSpec 映射与旧版 customConfig 兼容迁移（纯无状态工具）。
 */
public final class NginxSiteMapper {

    public static final String DEFAULT_HOST_STATIC_BASE = "/var/www/oci-start";

    private NginxSiteMapper() {
    }

    public static class LegacyCustom {
        public List<SiteLocation> locations = new ArrayList<SiteLocation>();
        public Integer listenPort;
        public Integer httpsPort;
        public Boolean forceHttps;
        public String extraConfig;
    }

    @SuppressWarnings("unchecked")
    public static LegacyCustom parseLegacyCustomConfig(ProxyConfig entity) {
        LegacyCustom res = new LegacyCustom();
        if (entity == null || entity.getCustomConfig() == null || entity.getCustomConfig().trim().isEmpty()) {
            return res;
        }
        String raw = entity.getCustomConfig().trim();
        if (!raw.startsWith("{")) {
            res.extraConfig = raw;
            return res;
        }
        Map<String, Object> map = NginxJson.read(raw, Map.class);
        if (map == null) {
            res.extraConfig = raw;
            return res;
        }
        boolean ssl = Boolean.TRUE.equals(entity.getEnableSsl());
        if (map.get("httpToHttps") != null) {
            res.forceHttps = Boolean.TRUE.equals(map.get("httpToHttps"))
                    || "true".equalsIgnoreCase(String.valueOf(map.get("httpToHttps")));
        }
        Integer oldListen = parseIntOrNull(map.get("listenPort"));
        Integer oldRedirect = parseIntOrNull(map.get("redirectPort"));
        if (ssl) {
            res.httpsPort = oldListen;
            res.listenPort = oldRedirect;
        } else {
            res.listenPort = oldListen;
        }

        Object targetsObj = map.get("targets");
        if (targetsObj instanceof List) {
            for (Object item : (List<?>) targetsObj) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<String, Object> t = (Map<String, Object>) item;
                if (t.get("enabled") != null && !Boolean.TRUE.equals(t.get("enabled"))
                        && !"true".equalsIgnoreCase(String.valueOf(t.get("enabled")))) {
                    continue;
                }
                String path = t.get("path") == null ? "/" : String.valueOf(t.get("path")).trim();
                if (path.isEmpty() || "/".equals(path)) {
                    continue;
                }
                String url = t.get("url") != null ? String.valueOf(t.get("url")).trim() : null;
                if (url == null || url.isEmpty()) {
                    continue;
                }
                SiteLocation loc = new SiteLocation();
                loc.setPath(path);
                loc.setTargetUrl(url);
                loc.setWebsocket(Boolean.TRUE.equals(t.get("websocket"))
                        || "true".equalsIgnoreCase(String.valueOf(t.get("websocket"))));
                String host = t.get("host") == null ? null : String.valueOf(t.get("host")).trim();
                loc.setHostHeader(host != null && !host.isEmpty() ? host : null);
                res.locations.add(loc);
            }
        }
        return res;
    }

    public static String resolveSiteType(ProxyConfig entity) {
        if (entity == null || entity.getSiteType() == null || entity.getSiteType().trim().isEmpty()) {
            return SiteSpec.PROXY;
        }
        return entity.getSiteType().trim().toUpperCase();
    }

    public static String resolveTargetUrl(ProxyConfig entity) {
        if (entity == null) {
            return null;
        }
        if (entity.getTargetUrl() != null && !entity.getTargetUrl().trim().isEmpty()) {
            return entity.getTargetUrl().trim();
        }
        if (!SiteSpec.PROXY.equals(resolveSiteType(entity))) {
            return null;
        }
        if (entity.getTargetHost() == null || "-".equals(entity.getTargetHost())) {
            return null;
        }
        String proto = (entity.getProtocol() == null || entity.getProtocol().trim().isEmpty())
                ? "http" : entity.getProtocol().trim();
        int port = entity.getTargetPort() != null ? entity.getTargetPort() : ("https".equalsIgnoreCase(proto) ? 443 : 80);
        return proto + "://" + entity.getTargetHost().trim() + ":" + port;
    }

    /** nginx 视角下的静态根目录（渲染与回显） */
    public static String resolveNginxStaticRoot(Long siteId, String customStaticRoot, String mode, String nginxRoot) {
        long id = siteId == null ? 0L : siteId;
        if (RenderContext.DOCKER.equals(mode)) {
            String base = nginxRoot == null ? "/etc/nginx/oci" : nginxRoot;
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            return base + "/www/site-" + id;
        }
        if (customStaticRoot != null && !customStaticRoot.trim().isEmpty()) {
            return customStaticRoot.trim();
        }
        return DEFAULT_HOST_STATIC_BASE + "/site-" + id;
    }

    /** Java 进程本地磁盘访问的静态根目录（创建占位文件与解压 zip 用） */
    public static Path resolveLocalStaticDir(Long siteId, String customStaticRoot, String mode, Path managedDir) {
        long id = siteId == null ? 0L : siteId;
        if (RenderContext.DOCKER.equals(mode)) {
            return managedDir.toAbsolutePath().normalize().resolve("www").resolve("site-" + id);
        }
        if (customStaticRoot != null && !customStaticRoot.trim().isEmpty()) {
            return Paths.get(customStaticRoot.trim());
        }
        return Paths.get(DEFAULT_HOST_STATIC_BASE, "site-" + id);
    }

    public static SiteSpec toSiteSpec(ProxyConfig entity, SslCertificate cert, String mode, String nginxRoot) {
        LegacyCustom legacy = parseLegacyCustomConfig(entity);
        SiteSpec spec = new SiteSpec();
        spec.setId(entity.getId() != null ? entity.getId() : 0L);
        String type = resolveSiteType(entity);
        spec.setSiteType(type);
        spec.setDomain(entity.getDomain());
        spec.setAliases(NginxJson.readStrings(entity.getAliases()));
        spec.setEnabled(entity.getConfigStatus() != ProxyConfig.ConfigStatus.DISABLED);

        spec.setTargetUrl(resolveTargetUrl(entity));
        spec.setWebsocket(Boolean.TRUE.equals(entity.getEnableWebSocket()));
        spec.setHostHeader(entity.getHostHeader());

        List<SiteLocation> locs = NginxJson.readList(entity.getLocations(), new TypeReference<List<SiteLocation>>() {
        });
        if (locs.isEmpty() && !legacy.locations.isEmpty()) {
            locs = legacy.locations;
        }
        spec.setLocations(locs);
        spec.setLoadBalance(NginxJson.read(entity.getLoadBalance(), LoadBalance.class));
        spec.setProxyTimeout(entity.getProxyTimeout());

        if (SiteSpec.STATIC.equals(type)) {
            spec.setStaticRoot(resolveNginxStaticRoot(entity.getId(), entity.getStaticRoot(), mode, nginxRoot));
            spec.setStaticIndex(entity.getStaticIndex() != null && !entity.getStaticIndex().trim().isEmpty()
                    ? entity.getStaticIndex().trim() : "index.html index.htm");
            spec.setSpaFallback(Boolean.TRUE.equals(entity.getSpaFallback()));
        } else if (SiteSpec.REDIRECT.equals(type)) {
            spec.setRedirectUrl(entity.getRedirectUrl());
            spec.setRedirectCode(entity.getRedirectCode() != null ? entity.getRedirectCode() : 301);
            spec.setRedirectKeepPath(Boolean.TRUE.equals(entity.getRedirectKeepPath()));
        }

        spec.setHttpsEnabled(Boolean.TRUE.equals(entity.getEnableSsl()));
        spec.setCertificateId(entity.getSslCertificateId());
        spec.setCertReady(isCertificateFilesReady(cert));
        spec.setForceHttps(entity.getForceHttps() != null
                ? Boolean.TRUE.equals(entity.getForceHttps())
                : (legacy.forceHttps != null ? Boolean.TRUE.equals(legacy.forceHttps) : false));
        spec.setHsts(Boolean.TRUE.equals(entity.getHsts()));
        spec.setCfRealIp(Boolean.TRUE.equals(entity.getCfRealIp()));
        spec.setListenPort(entity.getListenPort() != null ? entity.getListenPort()
                : (legacy.listenPort != null ? legacy.listenPort : 80));
        spec.setHttpsPort(entity.getHttpsPort() != null ? entity.getHttpsPort()
                : (legacy.httpsPort != null ? legacy.httpsPort : 443));
        spec.setMaxBodySize(entity.getMaxBodySize());
        String extra = entity.getExtraConfig() != null ? entity.getExtraConfig() : legacy.extraConfig;
        spec.setExtraConfig(extra);

        spec.setIpAllow(NginxJson.readStrings(entity.getIpAllow()));
        spec.setIpDeny(NginxJson.readStrings(entity.getIpDeny()));
        StoredBasicAuth auth = NginxJson.read(entity.getBasicAuth(), StoredBasicAuth.class);
        if (auth != null) {
            spec.setBasicAuthEnabled(auth.isEnabled());
            spec.setBasicAuthRealm(auth.getRealm());
            spec.setAuthUsers(auth.getUsers() != null ? auth.getUsers() : new ArrayList<StoredBasicAuth.User>());
        }
        return spec;
    }

    public static SiteView toSiteView(ProxyConfig entity, SslCertificate cert, String mode, String nginxRoot) {
        LegacyCustom legacy = parseLegacyCustomConfig(entity);
        SiteView v = new SiteView();
        v.setId(entity.getId());
        String type = resolveSiteType(entity);
        v.setSiteType(type);
        v.setDomain(entity.getDomain());
        v.setAliases(NginxJson.readStrings(entity.getAliases()));
        v.setTargetUrl(resolveTargetUrl(entity));
        v.setWebsocket(Boolean.TRUE.equals(entity.getEnableWebSocket()));
        v.setHostHeader(entity.getHostHeader());

        List<SiteLocation> locs = NginxJson.readList(entity.getLocations(), new TypeReference<List<SiteLocation>>() {
        });
        if (locs.isEmpty() && !legacy.locations.isEmpty()) {
            locs = legacy.locations;
        }
        v.setLocations(locs);
        v.setLoadBalance(NginxJson.read(entity.getLoadBalance(), LoadBalance.class));

        if (SiteSpec.STATIC.equals(type)) {
            v.setStaticRoot(resolveNginxStaticRoot(entity.getId(), entity.getStaticRoot(), mode, nginxRoot));
            v.setStaticIndex(entity.getStaticIndex() != null && !entity.getStaticIndex().trim().isEmpty()
                    ? entity.getStaticIndex().trim() : "index.html index.htm");
            v.setSpaFallback(Boolean.TRUE.equals(entity.getSpaFallback()));
        } else {
            v.setStaticRoot(entity.getStaticRoot());
            v.setStaticIndex(entity.getStaticIndex());
            v.setSpaFallback(Boolean.TRUE.equals(entity.getSpaFallback()));
        }

        v.setRedirectUrl(entity.getRedirectUrl());
        v.setRedirectCode(entity.getRedirectCode() != null ? entity.getRedirectCode() : 301);
        v.setRedirectKeepPath(Boolean.TRUE.equals(entity.getRedirectKeepPath()));

        v.setIpAllow(NginxJson.readStrings(entity.getIpAllow()));
        v.setIpDeny(NginxJson.readStrings(entity.getIpDeny()));
        v.setBasicAuth(toPublicBasicAuth(NginxJson.read(entity.getBasicAuth(), StoredBasicAuth.class)));

        v.setHttpsEnabled(Boolean.TRUE.equals(entity.getEnableSsl()));
        v.setCertificateId(entity.getSslCertificateId());
        v.setForceHttps(entity.getForceHttps() != null
                ? Boolean.TRUE.equals(entity.getForceHttps())
                : (legacy.forceHttps != null ? Boolean.TRUE.equals(legacy.forceHttps) : false));
        v.setHsts(Boolean.TRUE.equals(entity.getHsts()));
        v.setCfRealIp(Boolean.TRUE.equals(entity.getCfRealIp()));
        v.setListenPort(entity.getListenPort() != null ? entity.getListenPort()
                : (legacy.listenPort != null ? legacy.listenPort : 80));
        v.setHttpsPort(entity.getHttpsPort() != null ? entity.getHttpsPort()
                : (legacy.httpsPort != null ? legacy.httpsPort : 443));
        v.setMaxBodySize(entity.getMaxBodySize());
        v.setProxyTimeout(entity.getProxyTimeout());
        v.setExtraConfig(entity.getExtraConfig() != null ? entity.getExtraConfig() : legacy.extraConfig);

        boolean enabled = entity.getConfigStatus() != ProxyConfig.ConfigStatus.DISABLED;
        v.setEnabled(enabled);
        v.setStatus(entity.getConfigStatus() != null ? entity.getConfigStatus().name() : "PENDING");
        v.setCfManaged(Boolean.TRUE.equals(entity.getCfManaged()));
        v.setCfProxied(entity.getCfProxied());
        v.setCfZoneId(entity.getCfZoneId());
        v.setRemark(entity.getRemark());
        v.setCertificate(toCertificateBrief(cert));
        v.setCreateTime(NginxTimes.format(entity.getCreateTime()));
        v.setUpdateTime(NginxTimes.format(entity.getUpdateTime()));
        return v;
    }

    public static BasicAuth toPublicBasicAuth(StoredBasicAuth stored) {
        BasicAuth out = new BasicAuth();
        if (stored == null) {
            out.setEnabled(false);
            out.setRealm("Restricted");
            return out;
        }
        out.setEnabled(stored.isEnabled());
        out.setRealm(stored.getRealm() != null && !stored.getRealm().trim().isEmpty()
                ? stored.getRealm() : "Restricted");
        List<BasicAuthUser> users = new ArrayList<BasicAuthUser>();
        if (stored.getUsers() != null) {
            for (StoredBasicAuth.User su : stored.getUsers()) {
                if (su == null || su.getUsername() == null) {
                    continue;
                }
                BasicAuthUser u = new BasicAuthUser();
                u.setUsername(su.getUsername());
                u.setPassword(null);
                u.setHasPassword(Boolean.TRUE);
                users.add(u);
            }
        }
        out.setUsers(users);
        return out;
    }

    public static List<String> extractCertDomains(SslCertificate cert) {
        if (cert == null) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<String>();
        if (cert.getDomains() != null && !cert.getDomains().trim().isEmpty()) {
            for (String part : cert.getDomains().split(",")) {
                String d = part.trim();
                if (!d.isEmpty() && !list.contains(d)) {
                    list.add(d);
                }
            }
        }
        if (list.isEmpty() && cert.getDomain() != null && !cert.getDomain().trim().isEmpty()) {
            list.add(cert.getDomain().trim());
        }
        return list;
    }

    public static String deriveCertStatus(SslCertificate cert) {
        if (cert == null) {
            return null;
        }
        SslCertificate.CertificateStatus raw = cert.getStatus();
        if (raw == SslCertificate.CertificateStatus.PENDING || raw == SslCertificate.CertificateStatus.ERROR) {
            return raw.name();
        }
        LocalDateTime exp = cert.getExpireDate();
        if (exp != null) {
            LocalDateTime now = LocalDateTime.now();
            if (exp.isBefore(now)) {
                return SslCertificate.CertificateStatus.EXPIRED.name();
            }
            if (ChronoUnit.DAYS.between(now, exp) < 30) {
                return SslCertificate.CertificateStatus.EXPIRING_SOON.name();
            }
            return SslCertificate.CertificateStatus.VALID.name();
        }
        return raw != null ? raw.name() : SslCertificate.CertificateStatus.PENDING.name();
    }

    public static Long computeDaysLeft(SslCertificate cert) {
        if (cert == null || cert.getExpireDate() == null) {
            return null;
        }
        return ChronoUnit.DAYS.between(LocalDateTime.now(), cert.getExpireDate());
    }

    public static boolean isCertificateFilesReady(SslCertificate cert) {
        if (cert == null) {
            return false;
        }
        if (cert.getStatus() == SslCertificate.CertificateStatus.PENDING
                || cert.getStatus() == SslCertificate.CertificateStatus.ERROR) {
            return false;
        }
        if (cert.getCertificatePath() == null || cert.getPrivateKeyPath() == null) {
            return false;
        }
        return new File(cert.getCertificatePath()).isFile() && new File(cert.getPrivateKeyPath()).isFile();
    }

    public static CertificateBrief toCertificateBrief(SslCertificate cert) {
        if (cert == null) {
            return null;
        }
        CertificateBrief brief = new CertificateBrief();
        brief.setId(cert.getId());
        brief.setDomains(extractCertDomains(cert));
        brief.setStatus(deriveCertStatus(cert));
        brief.setExpireDate(NginxTimes.format(cert.getExpireDate()));
        brief.setDaysLeft(computeDaysLeft(cert));
        brief.setType(cert.getCertificateType() != null ? cert.getCertificateType().name() : null);
        return brief;
    }

    private static Integer parseIntOrNull(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(o).trim());
        } catch (Exception e) {
            return null;
        }
    }
}
