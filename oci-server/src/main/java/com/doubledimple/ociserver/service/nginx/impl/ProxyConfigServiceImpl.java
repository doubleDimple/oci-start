package com.doubledimple.ociserver.service.nginx.impl;

import com.doubledimple.dao.entity.NginxStream;
import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.dao.repository.NginxStreamRepository;
import com.doubledimple.dao.repository.ProxyConfigRepository;
import com.doubledimple.dao.repository.SslCertificateRepository;
import com.doubledimple.ociserver.pojo.request.nginx.SiteInput;
import com.doubledimple.ociserver.service.nginx.NginxManager;
import com.doubledimple.ociserver.service.nginx.NginxSiteMapper;
import com.doubledimple.ociserver.service.nginx.NginxStreamService;
import com.doubledimple.ociserver.service.nginx.ProxyConfigService;
import com.doubledimple.ociserver.service.nginx.model.BasicAuth;
import com.doubledimple.ociserver.service.nginx.model.BasicAuthUser;
import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import com.doubledimple.ociserver.service.nginx.model.SiteView;
import com.doubledimple.ociserver.service.nginx.model.StoredBasicAuth;
import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import com.doubledimple.ociserver.service.nginx.render.NginxConfigRenderer;
import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.render.SiteSpec;
import com.doubledimple.ociserver.service.nginx.support.DomainMatcher;
import com.doubledimple.ociserver.service.nginx.support.LogTail;
import com.doubledimple.ociserver.service.nginx.support.NetProbe;
import com.doubledimple.ociserver.service.nginx.support.NginxJson;
import com.doubledimple.ociserver.service.nginx.support.NginxValidation;
import com.doubledimple.ociserver.service.nginx.support.SshaPassword;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Nginx 站点管理实现（反代 / 静态 / 跳转 + 负载均衡 + 访问控制）
 */
@Slf4j
@Service
public class ProxyConfigServiceImpl implements ProxyConfigService {

    private static final Set<String> SITE_TYPES = new HashSet<String>(Arrays.asList("PROXY", "STATIC", "REDIRECT"));
    private static final Set<Integer> REDIRECT_CODES = new HashSet<Integer>(Arrays.asList(301, 302, 307, 308));
    private static final Set<String> LB_METHODS = new HashSet<String>(Arrays.asList("ROUND_ROBIN", "LEAST_CONN", "IP_HASH"));

    private static final long MAX_ZIP_BYTES = 100L * 1024 * 1024;
    private static final long MAX_UNCOMPRESSED_BYTES = 500L * 1024 * 1024;
    private static final int MAX_ZIP_FILES = 20000;

    @Resource
    private ProxyConfigRepository proxyConfigRepository;

    @Resource
    private SslCertificateRepository sslCertificateRepository;

    @Resource
    private NginxStreamRepository nginxStreamRepository;

    @Resource
    private NginxManager nginxManager;

    @Resource
    private NginxConfigRenderer renderer;

    @Override
    public List<SiteView> listSites() {
        List<ProxyConfig> all = proxyConfigRepository.findAll();
        Collections.sort(all, new Comparator<ProxyConfig>() {
            @Override
            public int compare(ProxyConfig a, ProxyConfig b) {
                return Long.compare(b.getId() != null ? b.getId() : 0L, a.getId() != null ? a.getId() : 0L);
            }
        });
        Map<Long, SslCertificate> certMap = loadCertMap();
        String mode = nginxManager.getMode();
        String root = nginxManager.getNginxRoot();
        List<SiteView> out = new ArrayList<SiteView>();
        for (ProxyConfig p : all) {
            SslCertificate cert = p.getSslCertificateId() != null ? certMap.get(p.getSslCertificateId()) : null;
            out.add(NginxSiteMapper.toSiteView(p, cert, mode, root));
        }
        return out;
    }

    @Override
    public SiteView getSite(Long id) {
        ProxyConfig entity = requireEntity(id);
        SslCertificate cert = entity.getSslCertificateId() != null
                ? sslCertificateRepository.findById(entity.getSslCertificateId()).orElse(null) : null;
        return NginxSiteMapper.toSiteView(entity, cert, nginxManager.getMode(), nginxManager.getNginxRoot());
    }

    @Override
    @Transactional
    public SiteView createSite(SiteInput input) {
        ProxyConfig entity = new ProxyConfig();
        applyInputAndValidate(entity, input, null);
        entity = proxyConfigRepository.saveAndFlush(entity);
        if (SiteSpec.STATIC.equals(NginxSiteMapper.resolveSiteType(entity))) {
            ensureStaticRootDirectory(entity);
        }
        nginxManager.apply("新建站点: " + entity.getDomain());
        return getSite(entity.getId());
    }

    @Override
    @Transactional
    public SiteView updateSite(Long id, SiteInput input) {
        ProxyConfig entity = requireEntity(id);
        applyInputAndValidate(entity, input, id);
        entity = proxyConfigRepository.saveAndFlush(entity);
        if (SiteSpec.STATIC.equals(NginxSiteMapper.resolveSiteType(entity))) {
            ensureStaticRootDirectory(entity);
        }
        nginxManager.apply("更新站点: " + entity.getDomain());
        return getSite(entity.getId());
    }

    @Override
    @Transactional
    public void deleteSite(Long id) {
        ProxyConfig entity = requireEntity(id);
        String domain = entity.getDomain();
        proxyConfigRepository.delete(entity);
        proxyConfigRepository.flush();
        nginxManager.apply("删除站点: " + domain);
    }

    @Override
    @Transactional
    public SiteView toggleSite(Long id, boolean enabled) {
        ProxyConfig entity = requireEntity(id);
        if (enabled) {
            int listenPort = entity.getListenPort() != null ? entity.getListenPort() : 80;
            int httpsPort = entity.getHttpsPort() != null ? entity.getHttpsPort() : 443;
            checkStreamPortConflicts(listenPort, Boolean.TRUE.equals(entity.getEnableSsl()) ? httpsPort : null);
        }
        entity.setConfigStatus(enabled ? ProxyConfig.ConfigStatus.PENDING : ProxyConfig.ConfigStatus.DISABLED);
        proxyConfigRepository.saveAndFlush(entity);
        nginxManager.apply((enabled ? "启用" : "停用") + "站点: " + entity.getDomain());
        return getSite(entity.getId());
    }

    @Override
    public Map<String, Object> probeSite(Long id) {
        ProxyConfig entity = requireEntity(id);
        String type = NginxSiteMapper.resolveSiteType(entity);
        Map<String, Object> out = new LinkedHashMap<String, Object>();

        if (SiteSpec.STATIC.equals(type)) {
            Path dir = NginxSiteMapper.resolveLocalStaticDir(entity.getId(), entity.getStaticRoot(),
                    nginxManager.getMode(), nginxManager.getManagedDir());
            boolean exists = Files.isDirectory(dir);
            out.put("reachable", exists);
            out.put("latencyMs", 0L);
            out.put("statusCode", null);
            out.put("error", exists ? null : "静态目录不存在: " + dir);
            return out;
        }

        if (SiteSpec.REDIRECT.equals(type)) {
            String url = entity.getRedirectUrl();
            long start = System.nanoTime();
            try {
                int code = NetProbe.httpStatus(url, 5000);
                out.put("reachable", true);
                out.put("latencyMs", (System.nanoTime() - start) / 1000000L);
                out.put("statusCode", code);
                out.put("error", null);
            } catch (Exception e) {
                out.put("reachable", false);
                out.put("latencyMs", null);
                out.put("statusCode", null);
                out.put("error", e.getMessage());
            }
            return out;
        }

        // PROXY
        LoadBalance lb = NginxJson.read(entity.getLoadBalance(), LoadBalance.class);
        if (lb != null && lb.isEnabled() && lb.getServers() != null && !lb.getServers().isEmpty()) {
            UpstreamServer pick = null;
            for (UpstreamServer s : lb.getServers()) {
                if (!s.isDown()) {
                    pick = s;
                    break;
                }
            }
            if (pick == null) {
                pick = lb.getServers().get(0);
            }
            String[] hp = NginxStreamService.splitHostPort(pick.getAddress());
            if (hp == null) {
                out.put("reachable", false);
                out.put("latencyMs", null);
                out.put("statusCode", null);
                out.put("error", "后端地址格式不正确: " + pick.getAddress());
                return out;
            }
            Map<String, Object> tcp = NetProbe.tcp(hp[0], Integer.parseInt(hp[1]), 4000);
            out.put("reachable", tcp.get("reachable"));
            out.put("latencyMs", tcp.get("latencyMs"));
            out.put("statusCode", null);
            out.put("error", tcp.get("error"));
            if (Boolean.TRUE.equals(tcp.get("reachable"))) {
                String scheme = entity.getProtocol() != null ? entity.getProtocol() : "http";
                try {
                    out.put("statusCode", NetProbe.httpStatus(scheme + "://" + pick.getAddress() + "/", 4000));
                } catch (Exception ignore) {
                    // TCP 通即可，HTTP 状态码仅作补充
                }
            }
            return out;
        }

        String targetUrl = NginxSiteMapper.resolveTargetUrl(entity);
        if (targetUrl == null) {
            out.put("reachable", false);
            out.put("latencyMs", null);
            out.put("statusCode", null);
            out.put("error", "未配置上游目标地址");
            return out;
        }
        try {
            URI uri = URI.create(targetUrl);
            String host = uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            Map<String, Object> tcp = NetProbe.tcp(host, port, 4000);
            out.put("reachable", tcp.get("reachable"));
            out.put("latencyMs", tcp.get("latencyMs"));
            out.put("statusCode", null);
            out.put("error", tcp.get("error"));
            if (Boolean.TRUE.equals(tcp.get("reachable"))) {
                try {
                    out.put("statusCode", NetProbe.httpStatus(targetUrl, 4000));
                } catch (Exception ignore) {
                    // ignore
                }
            }
        } catch (Exception e) {
            out.put("reachable", false);
            out.put("latencyMs", null);
            out.put("statusCode", null);
            out.put("error", e.getMessage());
        }
        return out;
    }

    @Override
    public Map<String, Object> previewSite(SiteInput input) {
        NginxValidation.require(input != null, "预览参数不能为空");
        SiteSpec spec = buildPreviewSpec(input);
        String version = nginxManager.getRuntime().inspect(nginxManager.getManagedDir()).getVersion();
        RenderContext ctx = nginxManager.buildRenderContext(version, nginxManager.getGlobalSettings(), false);
        String content = renderer.renderSitePreview(ctx, spec);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("content", content);
        return out;
    }

    @Override
    public Map<String, Object> tailSiteLogs(Long id, String type, int lines) {
        requireEntity(id);
        int clamped = Math.max(1, Math.min(2000, lines));
        boolean isError = "error".equalsIgnoreCase(type);
        String filename = "site-" + id + (isError ? ".error.log" : ".access.log");
        File logFile = nginxManager.getManagedDir().resolve("logs").resolve(filename).toFile();
        List<String> tail;
        try {
            tail = LogTail.tail(logFile, clamped);
        } catch (IOException e) {
            throw new IllegalStateException("读取站点日志失败: " + e.getMessage(), e);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("lines", tail);
        out.put("file", logFile.getAbsolutePath());
        return out;
    }

    @Override
    public Map<String, Object> uploadStaticZip(Long id, MultipartFile file) {
        ProxyConfig entity = requireEntity(id);
        NginxValidation.require(SiteSpec.STATIC.equals(NginxSiteMapper.resolveSiteType(entity)),
                "仅静态站点支持上传静态文件压缩包");
        NginxValidation.require(file != null && !file.isEmpty(), "请上传 .zip 文件");
        NginxValidation.require(file.getSize() <= MAX_ZIP_BYTES, "压缩包大小不能超过 100MB");
        String origName = file.getOriginalFilename();
        NginxValidation.require(origName != null && origName.toLowerCase(Locale.ROOT).endsWith(".zip"),
                "仅支持 .zip 格式压缩包");

        Path targetDir = NginxSiteMapper.resolveLocalStaticDir(entity.getId(), entity.getStaticRoot(),
                nginxManager.getMode(), nginxManager.getManagedDir()).toAbsolutePath().normalize();
        String displayRoot = NginxSiteMapper.resolveNginxStaticRoot(entity.getId(), entity.getStaticRoot(),
                nginxManager.getMode(), nginxManager.getNginxRoot());

        Path tempZip = null;
        try {
            tempZip = Files.createTempFile("oci-static-", ".zip");
            try (InputStream in = file.getInputStream(); OutputStream out = Files.newOutputStream(tempZip)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }

            int extracted = extractZipSafely(tempZip.toFile(), targetDir);
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("files", extracted);
            result.put("root", displayRoot);
            return result;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("解压静态站点压缩包失败: " + e.getMessage(), e);
        } finally {
            if (tempZip != null) {
                try {
                    Files.deleteIfExists(tempZip);
                } catch (IOException ignore) {
                    // ignore
                }
            }
        }
    }

    @Override
    @Transactional
    public UpsertSiteResult upsertProvisionedSite(String domain, String targetUrl, boolean websocket, boolean cfRealIp,
                                                  boolean httpsEnabled, Long certificateId, boolean forceHttps,
                                                  boolean cfProxied, String cfZoneId) {
        String normDomain = NginxValidation.normalizeDomain(domain);
        ProxyConfig existing = findByDomain(normDomain);
        boolean updated = existing != null;
        ProxyConfig entity = updated ? existing : new ProxyConfig();

        entity.setSiteType(SiteSpec.PROXY);
        entity.setDomain(normDomain);
        entity.setTargetUrl(targetUrl.trim());
        backfillLegacyTargetColumns(entity, targetUrl.trim());
        entity.setEnableWebSocket(websocket);
        entity.setCfRealIp(cfRealIp);
        entity.setEnableSsl(httpsEnabled);
        entity.setSslCertificateId(httpsEnabled ? certificateId : null);
        entity.setSslStatus(httpsEnabled && certificateId != null
                ? ProxyConfig.SslStatus.CONFIGURED : ProxyConfig.SslStatus.NOT_CONFIGURED);
        entity.setForceHttps(httpsEnabled && forceHttps);
        if (entity.getListenPort() == null) {
            entity.setListenPort(80);
        }
        if (entity.getHttpsPort() == null) {
            entity.setHttpsPort(443);
        }
        entity.setConfigStatus(ProxyConfig.ConfigStatus.PENDING);
        entity.setCfManaged(true);
        entity.setCfProxied(cfProxied);
        entity.setCfZoneId(cfZoneId);
        entity.setCustomConfig(null);

        entity = proxyConfigRepository.saveAndFlush(entity);
        return new UpsertSiteResult(entity.getId(), updated);
    }

    @Override
    @Transactional
    public void syncProxySslStatusByCertificate(Long sslCertificateId) {
        if (sslCertificateId == null) {
            return;
        }
        SslCertificate cert = sslCertificateRepository.findById(sslCertificateId).orElse(null);
        if (cert == null) {
            return;
        }
        String derived = NginxSiteMapper.deriveCertStatus(cert);
        ProxyConfig.SslStatus target;
        if ("VALID".equals(derived) || "EXPIRING_SOON".equals(derived)) {
            target = ProxyConfig.SslStatus.CONFIGURED;
        } else if ("PENDING".equals(derived)) {
            target = ProxyConfig.SslStatus.PENDING;
        } else {
            target = ProxyConfig.SslStatus.ERROR;
        }
        for (ProxyConfig p : proxyConfigRepository.findBySslCertificateId(sslCertificateId)) {
            if (p.getSslStatus() != target) {
                p.setSslStatus(target);
                proxyConfigRepository.save(p);
            }
        }
    }

    private void applyInputAndValidate(ProxyConfig entity, SiteInput input, Long selfId) {
        NginxValidation.require(input != null, "站点配置不能为空");

        String type = (input.getSiteType() == null || input.getSiteType().trim().isEmpty())
                ? SiteSpec.PROXY : input.getSiteType().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require(SITE_TYPES.contains(type), "站点类型必须为 PROXY / STATIC / REDIRECT");

        String domain = NginxValidation.normalizeDomain(input.getDomain());
        NginxValidation.require(NginxValidation.isValidDomain(domain), "主域名格式不正确: " + input.getDomain());

        List<String> aliases = NginxValidation.normalizeDomains(input.getAliases(), "别名域名");
        aliases.remove(domain);

        checkDomainUniqueness(selfId, domain, aliases);

        int listenPort = input.getListenPort() != null ? input.getListenPort() : 80;
        int httpsPort = input.getHttpsPort() != null ? input.getHttpsPort() : 443;
        NginxValidation.require(NginxValidation.isValidPort(listenPort), "HTTP 端口必须在 1–65535 之间");
        NginxValidation.require(NginxValidation.isValidPort(httpsPort), "HTTPS 端口必须在 1–65535 之间");
        if (input.isHttpsEnabled()) {
            NginxValidation.require(listenPort != httpsPort, "HTTP 与 HTTPS 监听端口不能相同");
        }

        boolean enabled = input.getEnabled() != null ? input.getEnabled() : true;
        if (enabled) {
            checkStreamPortConflicts(listenPort, input.isHttpsEnabled() ? httpsPort : null);
        }

        String maxBodySize = (input.getMaxBodySize() != null && !input.getMaxBodySize().trim().isEmpty())
                ? input.getMaxBodySize().trim() : null;
        if (maxBodySize != null) {
            NginxValidation.require(NginxValidation.isValidBodySize(maxBodySize),
                    "单站点请求体上限格式不正确（示例：50m、1g）");
        }

        if (input.getProxyTimeout() != null) {
            NginxValidation.require(input.getProxyTimeout() >= 1 && input.getProxyTimeout() <= 86400,
                    "代理超时必须在 1–86400 秒之间");
        }

        if (input.getExtraConfig() != null && !input.getExtraConfig().trim().isEmpty()) {
            NginxValidation.require(NginxValidation.isBalancedConfig(input.getExtraConfig()),
                    "附加 Nginx 指令花括号未配平或引号未闭合");
        }

        List<String> ipAllow = NginxValidation.normalizeIpList(input.getIpAllow(), "IP 白名单");
        List<String> ipDeny = NginxValidation.normalizeIpList(input.getIpDeny(), "IP 黑名单");
        StoredBasicAuth existingAuth = NginxJson.read(entity.getBasicAuth(), StoredBasicAuth.class);
        StoredBasicAuth storedAuth = buildStoredBasicAuth(input.getBasicAuth(), existingAuth);

        // HTTPS 与证书校验
        if (input.isHttpsEnabled()) {
            NginxValidation.require(input.getCertificateId() != null, "启用 HTTPS 必须选择证书");
            SslCertificate cert = sslCertificateRepository.findById(input.getCertificateId())
                    .orElseThrow(() -> new IllegalArgumentException("所选证书不存在: " + input.getCertificateId()));
            String certStatus = NginxSiteMapper.deriveCertStatus(cert);
            NginxValidation.require("VALID".equals(certStatus) || "EXPIRING_SOON".equals(certStatus),
                    "所选证书状态不可用（当前：" + certStatus + "），需为有效证书");
            List<String> certDomains = NginxSiteMapper.extractCertDomains(cert);
            NginxValidation.require(DomainMatcher.coversAny(certDomains, domain),
                    "所选证书未覆盖域名 " + domain + "（证书域名：" + String.join(", ", certDomains) + "）");
            entity.setEnableSsl(true);
            entity.setSslCertificateId(cert.getId());
            entity.setSslStatus(ProxyConfig.SslStatus.CONFIGURED);
        } else {
            entity.setEnableSsl(false);
            entity.setSslCertificateId(input.getCertificateId());
            entity.setSslStatus(ProxyConfig.SslStatus.NOT_CONFIGURED);
        }

        // 按站点类型校验与回填
        entity.setSiteType(type);
        entity.setDomain(domain);
        entity.setAliases(NginxJson.writeListOrNull(aliases));

        if (SiteSpec.PROXY.equals(type)) {
            NginxValidation.require(NginxValidation.isValidTargetUrl(input.getTargetUrl()),
                    "目标地址格式不正确，需为 http(s)://host[:port][/path]");
            String targetUrl = input.getTargetUrl().trim();
            entity.setTargetUrl(targetUrl);
            backfillLegacyTargetColumns(entity, targetUrl);

            String hostHeader = (input.getHostHeader() != null && !input.getHostHeader().trim().isEmpty())
                    ? input.getHostHeader().trim() : null;
            if (hostHeader != null) {
                NginxValidation.require(NginxValidation.isValidHostHeader(hostHeader), "Host 请求头格式不正确");
            }
            entity.setHostHeader(hostHeader);
            entity.setEnableWebSocket(input.isWebsocket());
            entity.setLocations(NginxJson.writeListOrNull(validateLocations(input.getLocations())));
            entity.setLoadBalance(NginxJson.write(validateLoadBalance(input.getLoadBalance())));
            entity.setProxyTimeout(input.getProxyTimeout());
            entity.setStaticRoot(null);
            entity.setStaticIndex(null);
            entity.setSpaFallback(false);
            entity.setRedirectUrl(null);
            entity.setRedirectCode(null);
            entity.setRedirectKeepPath(false);
        } else if (SiteSpec.STATIC.equals(type)) {
            entity.setTargetUrl(null);
            entity.setTargetHost("-");
            entity.setTargetPort(0);
            entity.setProtocol("http");
            entity.setEnableWebSocket(false);
            entity.setHostHeader(null);
            entity.setLocations(null);
            entity.setLoadBalance(null);
            entity.setProxyTimeout(null);

            String index = (input.getStaticIndex() == null || input.getStaticIndex().trim().isEmpty())
                    ? "index.html index.htm" : input.getStaticIndex().trim();
            NginxValidation.require(NginxValidation.isValidStaticIndex(index), "默认首页文件格式不正确");
            entity.setStaticIndex(index);
            entity.setSpaFallback(input.isSpaFallback());

            if (RenderContext.HOST.equals(nginxManager.getMode())) {
                String customRoot = input.getStaticRoot() == null ? "" : input.getStaticRoot().trim();
                if (!customRoot.isEmpty() && !customRoot.equals(NginxSiteMapper.DEFAULT_HOST_STATIC_BASE + "/site-" + selfId)) {
                    NginxValidation.require(NginxValidation.isSafeStaticRoot(customRoot),
                            "自定义静态根目录必须为合法的绝对路径，且不能位于系统目录");
                    entity.setStaticRoot(customRoot);
                } else {
                    entity.setStaticRoot(null);
                }
            } else {
                entity.setStaticRoot(null);
            }
            entity.setRedirectUrl(null);
            entity.setRedirectCode(null);
            entity.setRedirectKeepPath(false);
        } else {
            // REDIRECT
            NginxValidation.require(NginxValidation.isValidRedirectUrl(input.getRedirectUrl()),
                    "跳转目标地址格式不正确，需以 http:// 或 https:// 开头");
            int code = input.getRedirectCode() != null ? input.getRedirectCode() : 301;
            NginxValidation.require(REDIRECT_CODES.contains(code), "跳转状态码仅支持 301 / 302 / 307 / 308");
            entity.setTargetUrl(null);
            entity.setTargetHost("-");
            entity.setTargetPort(0);
            entity.setProtocol("http");
            entity.setEnableWebSocket(false);
            entity.setHostHeader(null);
            entity.setLocations(null);
            entity.setLoadBalance(null);
            entity.setProxyTimeout(null);
            entity.setStaticRoot(null);
            entity.setStaticIndex(null);
            entity.setSpaFallback(false);
            entity.setRedirectUrl(input.getRedirectUrl().trim());
            entity.setRedirectCode(code);
            entity.setRedirectKeepPath(input.isRedirectKeepPath());
        }

        entity.setForceHttps(input.isForceHttps());
        entity.setHsts(input.isHsts());
        entity.setCfRealIp(input.isCfRealIp());
        entity.setListenPort(listenPort);
        entity.setHttpsPort(httpsPort);
        entity.setMaxBodySize(maxBodySize);
        entity.setExtraConfig(input.getExtraConfig() != null && !input.getExtraConfig().trim().isEmpty()
                ? input.getExtraConfig() : null);
        entity.setIpAllow(NginxJson.writeListOrNull(ipAllow));
        entity.setIpDeny(NginxJson.writeListOrNull(ipDeny));
        entity.setBasicAuth(storedAuth != null ? NginxJson.write(storedAuth) : null);
        entity.setConfigStatus(enabled ? ProxyConfig.ConfigStatus.PENDING : ProxyConfig.ConfigStatus.DISABLED);
        entity.setRemark(input.getRemark());
        // 清理旧版 customConfig（迁移完成）
        entity.setCustomConfig(null);
    }

    private List<SiteLocation> validateLocations(List<SiteLocation> input) {
        List<SiteLocation> out = new ArrayList<SiteLocation>();
        if (input == null) {
            return out;
        }
        Set<String> paths = new HashSet<String>();
        for (SiteLocation raw : input) {
            if (raw == null) {
                continue;
            }
            String path = raw.getPath() == null ? "" : raw.getPath().trim();
            NginxValidation.require(NginxValidation.isValidLocationPath(path) && !"/".equals(path),
                    "附加路径格式不正确且不能为根路径 /: " + path);
            NginxValidation.require(paths.add(path), "附加路径重复: " + path);
            NginxValidation.require(NginxValidation.isValidTargetUrl(raw.getTargetUrl()),
                    "附加路径 " + path + " 的目标地址格式不正确");
            String host = (raw.getHostHeader() != null && !raw.getHostHeader().trim().isEmpty())
                    ? raw.getHostHeader().trim() : null;
            if (host != null) {
                NginxValidation.require(NginxValidation.isValidHostHeader(host),
                        "附加路径 " + path + " 的 Host 请求头格式不正确");
            }
            SiteLocation loc = new SiteLocation();
            loc.setPath(path);
            loc.setTargetUrl(raw.getTargetUrl().trim());
            loc.setWebsocket(raw.isWebsocket());
            loc.setHostHeader(host);
            out.add(loc);
        }
        return out;
    }

    private LoadBalance validateLoadBalance(LoadBalance input) {
        if (input == null || !input.isEnabled()) {
            return null;
        }
        String method = (input.getMethod() == null || input.getMethod().trim().isEmpty())
                ? "ROUND_ROBIN" : input.getMethod().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require(LB_METHODS.contains(method), "负载均衡算法必须为 ROUND_ROBIN / LEAST_CONN / IP_HASH");
        List<UpstreamServer> servers = NginxStreamService.validateServers(input.getServers());
        if (input.getKeepalive() != null) {
            NginxValidation.require(input.getKeepalive() >= 1 && input.getKeepalive() <= 10000,
                    "upstream keepalive 必须在 1–10000 之间");
        }
        LoadBalance lb = new LoadBalance();
        lb.setEnabled(true);
        lb.setMethod(method);
        lb.setServers(servers);
        lb.setKeepalive(input.getKeepalive());
        return lb;
    }

    private StoredBasicAuth buildStoredBasicAuth(BasicAuth input, StoredBasicAuth existing) {
        if (input == null) {
            return null;
        }
        String realm = (input.getRealm() == null || input.getRealm().trim().isEmpty())
                ? "Restricted" : input.getRealm().trim();
        NginxValidation.require(NginxValidation.isValidRealm(realm), "Basic Auth 提示语（realm）包含非法字符或过长");

        Map<String, String> existingHashes = new HashMap<String, String>();
        if (existing != null && existing.getUsers() != null) {
            for (StoredBasicAuth.User eu : existing.getUsers()) {
                if (eu != null && eu.getUsername() != null && eu.getHash() != null) {
                    existingHashes.put(eu.getUsername(), eu.getHash());
                }
            }
        }

        List<StoredBasicAuth.User> outUsers = new ArrayList<StoredBasicAuth.User>();
        Set<String> seen = new HashSet<String>();
        if (input.getUsers() != null) {
            for (BasicAuthUser u : input.getUsers()) {
                if (u == null) {
                    continue;
                }
                String username = u.getUsername() == null ? "" : u.getUsername().trim();
                NginxValidation.require(NginxValidation.isValidUsername(username),
                        "Basic Auth 用户名不合法（1–64 位字母数字及 . _ @ -）: " + username);
                NginxValidation.require(seen.add(username), "Basic Auth 用户名重复: " + username);

                String hash;
                if (u.getPassword() != null && !u.getPassword().isEmpty()) {
                    hash = SshaPassword.hash(u.getPassword());
                } else {
                    hash = existingHashes.get(username);
                    NginxValidation.require(hash != null && !hash.isEmpty(),
                            "新增 Basic Auth 用户「" + username + "」必须填写密码");
                }
                StoredBasicAuth.User su = new StoredBasicAuth.User();
                su.setUsername(username);
                su.setHash(hash);
                outUsers.add(su);
            }
        }

        if (input.isEnabled()) {
            NginxValidation.require(!outUsers.isEmpty(), "启用 Basic Auth 至少需要 1 个用户");
        }
        if (!input.isEnabled() && outUsers.isEmpty()) {
            return null;
        }
        StoredBasicAuth out = new StoredBasicAuth();
        out.setEnabled(input.isEnabled());
        out.setRealm(realm);
        out.setUsers(outUsers);
        return out;
    }

    private void checkDomainUniqueness(Long selfId, String domain, List<String> aliases) {
        Set<String> requested = new HashSet<String>();
        requested.add(domain);
        requested.addAll(aliases);

        for (ProxyConfig other : proxyConfigRepository.findAll()) {
            if (selfId != null && selfId.equals(other.getId())) {
                continue;
            }
            String otherDomain = NginxValidation.normalizeDomain(other.getDomain());
            if (requested.contains(otherDomain)) {
                throw new IllegalArgumentException("域名已被其他站点使用: " + otherDomain);
            }
            for (String alias : NginxJson.readStrings(other.getAliases())) {
                String normAlias = NginxValidation.normalizeDomain(alias);
                if (requested.contains(normAlias)) {
                    throw new IllegalArgumentException("域名已被站点「" + otherDomain + "」用作别名: " + normAlias);
                }
            }
        }
    }

    private void checkStreamPortConflicts(int listenPort, Integer httpsPort) {
        for (NginxStream s : nginxStreamRepository.findAll()) {
            if (!Boolean.TRUE.equals(s.getEnabled()) || s.getListenPort() == null) {
                continue;
            }
            if ("UDP".equalsIgnoreCase(s.getProtocol())) {
                continue;
            }
            int sp = s.getListenPort();
            if (sp == listenPort || (httpsPort != null && sp == httpsPort)) {
                throw new IllegalArgumentException("端口 " + sp + " 已被 Stream 规则「" + s.getName() + "」占用");
            }
        }
    }

    private void backfillLegacyTargetColumns(ProxyConfig entity, String targetUrl) {
        URI uri = URI.create(targetUrl);
        String scheme = uri.getScheme() == null ? "http" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        entity.setProtocol(scheme);
        entity.setTargetHost(host);
        entity.setTargetPort(port);
    }

    private void ensureStaticRootDirectory(ProxyConfig entity) {
        Path dir = NginxSiteMapper.resolveLocalStaticDir(entity.getId(), entity.getStaticRoot(),
                nginxManager.getMode(), nginxManager.getManagedDir());
        try {
            Files.createDirectories(dir);
            NginxManager.chmod755Quietly(dir.getParent());
            NginxManager.chmod755Quietly(dir);
            String[] existing = dir.toFile().list();
            if (existing == null || existing.length == 0) {
                String html = "<!doctype html>\n<html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                        + "<title>" + entity.getDomain() + "</title></head>"
                        + "<body style=\"font-family:-apple-system,sans-serif;padding:48px;color:#1d1d1f\">"
                        + "<h1>" + entity.getDomain() + "</h1>"
                        + "<p>Static site managed by oci-start. Upload a .zip package to replace this page.</p>"
                        + "</body></html>\n";
                Path indexFile = dir.resolve("index.html");
                Files.write(indexFile, html.getBytes(StandardCharsets.UTF_8));
                NginxManager.chmod644Quietly(indexFile);
            }
        } catch (IOException e) {
            // 若用户填写了自定义目录且无法创建，直接报错；默认目录在非 root 开发机上仅记警告
            if (entity.getStaticRoot() != null && !entity.getStaticRoot().trim().isEmpty()) {
                throw new IllegalStateException("无法创建静态根目录 " + dir + ": " + e.getMessage(), e);
            }
            log.warn("创建默认静态根目录失败（{}）：{}", dir, e.getMessage());
        }
    }

    private int extractZipSafely(File zipFile, Path targetDir) throws IOException {
        try (ZipFile zf = new ZipFile(zipFile, StandardCharsets.UTF_8)) {
            List<ZipEntry> entries = new ArrayList<ZipEntry>();
            Set<String> topLevels = new HashSet<String>();
            boolean allInDir = true;
            long totalSize = 0;

            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                String name = normalizeZipName(entry.getName());
                if (name.isEmpty() || shouldIgnoreZipEntry(name)) {
                    continue;
                }
                if (name.startsWith("/") || name.contains("..") && isPathTraversal(name)) {
                    throw new IllegalArgumentException("压缩包包含非法路径（Zip Slip）: " + entry.getName());
                }
                entries.add(entry);
                if (entries.size() > MAX_ZIP_FILES) {
                    throw new IllegalArgumentException("压缩包文件数量超过限制（最多 " + MAX_ZIP_FILES + " 个）");
                }
                if (entry.getSize() > 0) {
                    totalSize += entry.getSize();
                    if (totalSize > MAX_UNCOMPRESSED_BYTES) {
                        throw new IllegalArgumentException("解压后总大小超过 500MB 限制");
                    }
                }
                int slash = name.indexOf('/');
                if (slash <= 0) {
                    allInDir = false;
                } else {
                    topLevels.add(name.substring(0, slash));
                }
            }

            String stripPrefix = (allInDir && topLevels.size() == 1) ? topLevels.iterator().next() + "/" : "";

            // 预检查所有目标路径
            for (ZipEntry entry : entries) {
                String rel = stripPrefix(normalizeZipName(entry.getName()), stripPrefix);
                if (rel.isEmpty()) {
                    continue;
                }
                Path resolved = targetDir.resolve(rel).normalize();
                if (!resolved.startsWith(targetDir)) {
                    throw new IllegalArgumentException("压缩包包含非法路径（Zip Slip）: " + entry.getName());
                }
            }

            // 清空原目录并重建
            if (Files.exists(targetDir)) {
                deleteChildren(targetDir.toFile());
            } else {
                Files.createDirectories(targetDir);
            }

            int fileCount = 0;
            long writtenBytes = 0;
            byte[] buf = new byte[8192];
            for (ZipEntry entry : entries) {
                String rel = stripPrefix(normalizeZipName(entry.getName()), stripPrefix);
                if (rel.isEmpty()) {
                    continue;
                }
                Path resolved = targetDir.resolve(rel).normalize();
                if (!resolved.startsWith(targetDir)) {
                    throw new IllegalArgumentException("压缩包包含非法路径: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                    NginxManager.chmod755Quietly(resolved);
                    continue;
                }
                if (resolved.getParent() != null) {
                    Files.createDirectories(resolved.getParent());
                    NginxManager.chmod755Quietly(resolved.getParent());
                }
                try (InputStream in = zf.getInputStream(entry);
                     OutputStream out = new FileOutputStream(resolved.toFile())) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        writtenBytes += n;
                        if (writtenBytes > MAX_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException("解压后总大小超过 500MB 限制");
                        }
                        out.write(buf, 0, n);
                    }
                }
                NginxManager.chmod644Quietly(resolved);
                fileCount++;
            }
            NginxManager.chmod755Quietly(targetDir);
            return fileCount;
        }
    }

    private static String normalizeZipName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace('\\', '/');
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        return s;
    }

    private static boolean shouldIgnoreZipEntry(String name) {
        return name.startsWith("__MACOSX/") || name.equals("__MACOSX")
                || name.endsWith("/.DS_Store") || name.equals(".DS_Store");
    }

    private static boolean isPathTraversal(String name) {
        for (String seg : name.split("/")) {
            if ("..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    private static String stripPrefix(String name, String prefix) {
        if (!prefix.isEmpty() && name.startsWith(prefix)) {
            return name.substring(prefix.length());
        }
        return name;
    }

    private static void deleteChildren(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (f.isDirectory()) {
                deleteChildren(f);
            }
            f.delete();
        }
    }

    private SiteSpec buildPreviewSpec(SiteInput input) {
        SiteSpec spec = new SiteSpec();
        spec.setId(input.getId() != null ? input.getId() : 0L);
        String type = (input.getSiteType() == null || input.getSiteType().trim().isEmpty())
                ? SiteSpec.PROXY : input.getSiteType().trim().toUpperCase(Locale.ROOT);
        spec.setSiteType(type);
        spec.setDomain(input.getDomain() != null && !input.getDomain().trim().isEmpty()
                ? NginxValidation.normalizeDomain(input.getDomain()) : "example.com");
        spec.setAliases(input.getAliases() != null ? input.getAliases() : new ArrayList<String>());
        spec.setEnabled(true);
        spec.setTargetUrl(input.getTargetUrl() != null ? input.getTargetUrl().trim() : "http://127.0.0.1:8080");
        spec.setWebsocket(input.isWebsocket());
        spec.setHostHeader(input.getHostHeader());
        spec.setLocations(input.getLocations() != null ? input.getLocations() : new ArrayList<SiteLocation>());
        spec.setLoadBalance(input.getLoadBalance());
        spec.setProxyTimeout(input.getProxyTimeout());

        if (SiteSpec.STATIC.equals(type)) {
            spec.setStaticRoot(NginxSiteMapper.resolveNginxStaticRoot(input.getId(), input.getStaticRoot(),
                    nginxManager.getMode(), nginxManager.getNginxRoot()));
            spec.setStaticIndex(input.getStaticIndex() != null && !input.getStaticIndex().trim().isEmpty()
                    ? input.getStaticIndex().trim() : "index.html index.htm");
            spec.setSpaFallback(input.isSpaFallback());
        } else if (SiteSpec.REDIRECT.equals(type)) {
            spec.setRedirectUrl(input.getRedirectUrl());
            spec.setRedirectCode(input.getRedirectCode() != null ? input.getRedirectCode() : 301);
            spec.setRedirectKeepPath(input.isRedirectKeepPath());
        }

        spec.setHttpsEnabled(input.isHttpsEnabled());
        spec.setCertificateId(input.getCertificateId());
        if (input.isHttpsEnabled() && input.getCertificateId() != null) {
            SslCertificate cert = sslCertificateRepository.findById(input.getCertificateId()).orElse(null);
            spec.setCertReady(cert != null);
        }
        spec.setForceHttps(input.isForceHttps());
        spec.setHsts(input.isHsts());
        spec.setCfRealIp(input.isCfRealIp());
        spec.setListenPort(input.getListenPort() != null ? input.getListenPort() : 80);
        spec.setHttpsPort(input.getHttpsPort() != null ? input.getHttpsPort() : 443);
        spec.setMaxBodySize(input.getMaxBodySize());
        spec.setExtraConfig(input.getExtraConfig());
        spec.setIpAllow(input.getIpAllow() != null ? input.getIpAllow() : new ArrayList<String>());
        spec.setIpDeny(input.getIpDeny() != null ? input.getIpDeny() : new ArrayList<String>());

        if (input.getBasicAuth() != null && input.getBasicAuth().isEnabled()) {
            spec.setBasicAuthEnabled(true);
            spec.setBasicAuthRealm(input.getBasicAuth().getRealm());
            List<StoredBasicAuth.User> previewUsers = new ArrayList<StoredBasicAuth.User>();
            if (input.getBasicAuth().getUsers() != null) {
                for (BasicAuthUser u : input.getBasicAuth().getUsers()) {
                    if (u != null && u.getUsername() != null && !u.getUsername().trim().isEmpty()) {
                        StoredBasicAuth.User su = new StoredBasicAuth.User();
                        su.setUsername(u.getUsername().trim());
                        su.setHash("{SSHA}preview");
                        previewUsers.add(su);
                    }
                }
            }
            spec.setAuthUsers(previewUsers);
        }
        return spec;
    }

    private ProxyConfig requireEntity(Long id) {
        return proxyConfigRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("站点不存在: " + id));
    }

    private ProxyConfig findByDomain(String normDomain) {
        for (ProxyConfig p : proxyConfigRepository.findAll()) {
            if (normDomain.equalsIgnoreCase(NginxValidation.normalizeDomain(p.getDomain()))) {
                return p;
            }
        }
        return null;
    }

    private Map<Long, SslCertificate> loadCertMap() {
        Map<Long, SslCertificate> map = new HashMap<Long, SslCertificate>();
        for (SslCertificate c : sslCertificateRepository.findAll()) {
            map.put(c.getId(), c);
        }
        return map;
    }
}
