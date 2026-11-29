package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.dao.repository.SslCertificateRepository;
import com.doubledimple.ocicommon.utils.IpUtils;
import com.doubledimple.ociserver.pojo.request.CloudflareConfig;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateIssueRequest;
import com.doubledimple.ociserver.pojo.request.nginx.ProvisionRequest;
import com.doubledimple.ociserver.service.nginx.model.ApplyResult;
import com.doubledimple.ociserver.service.nginx.runtime.RuntimeStatus;
import com.doubledimple.ociserver.service.nginx.support.DomainMatcher;
import com.doubledimple.ociserver.service.nginx.support.NetProbe;
import com.doubledimple.ociserver.service.nginx.support.NginxValidation;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import com.doubledimple.ociserver.service.nginx.task.NginxTaskRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cloudflare 一键反代流水线服务（契约 §5）
 */
@Slf4j
@Service
public class NginxProvisionService {

    private static final String[][] PROVISION_STEPS = new String[][]{
            {"precheck", "环境与目标预检"},
            {"dns", "写入 Cloudflare DNS"},
            {"certificate", "准备 SSL 证书"},
            {"sslMode", "检查 Cloudflare SSL 模式"},
            {"site", "保存站点配置"},
            {"reload", "重载 Nginx"},
            {"verify", "回源自检"}
    };

    @Value("${server.port:9856}")
    private int panelPort;

    @Resource
    private CloudflareEdgeClient cloudflareEdgeClient;

    @Resource
    private SslCertificateService sslCertificateService;

    @Resource
    private SslCertificateRepository sslCertificateRepository;

    @Resource
    private ProxyConfigService proxyConfigService;

    @Resource
    private NginxManager nginxManager;

    @Resource
    private NginxTaskRegistry taskRegistry;

    public Map<String, Object> getContext() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String problem = cloudflareEdgeClient.checkConfigProblem();
        boolean cfReady = (problem == null);
        List<Map<String, Object>> zones = new ArrayList<Map<String, Object>>();

        if (cfReady) {
            try {
                for (CloudflareEdgeClient.ZoneInfo z : cloudflareEdgeClient.listZones()) {
                    Map<String, Object> zm = new LinkedHashMap<String, Object>();
                    zm.put("id", z.getId());
                    zm.put("name", z.getName());
                    zones.add(zm);
                }
            } catch (Exception e) {
                cfReady = false;
                problem = "获取 Cloudflare Zone 列表失败：" + e.getMessage();
            }
        }

        String publicIpv4 = null;
        try {
            String ip = IpUtils.getPublicIp();
            if (NginxValidation.isValidIpv4(ip)) {
                publicIpv4 = ip.trim();
            }
        } catch (Exception ignore) {
            // offline or unreachable
        }

        String defaultEmail = (String) sslCertificateService.getAcmeSettings().get("email");
        if (defaultEmail == null || defaultEmail.trim().isEmpty()) {
            CloudflareConfig cfg = cloudflareEdgeClient.getConfig();
            if (cfg != null && cfg.getEmail() != null && !cfg.getEmail().trim().isEmpty()) {
                defaultEmail = cfg.getEmail().trim();
            }
        }

        out.put("cloudflareReady", cfReady);
        out.put("cloudflareProblem", problem);
        out.put("publicIpv4", publicIpv4);
        out.put("zones", zones);
        out.put("defaultEmail", defaultEmail);
        out.put("panelPort", panelPort);
        return out;
    }

    public String startProvision(final ProvisionRequest req) {
        NginxValidation.require(req != null, "一键反代参数不能为空");
        NginxValidation.require(req.getZoneId() != null && !req.getZoneId().trim().isEmpty(), "请选择 Cloudflare Zone");
        NginxValidation.require(req.getZoneName() != null && !req.getZoneName().trim().isEmpty(), "Zone 域名不能为空");
        NginxValidation.require(NginxValidation.isValidTargetUrl(req.getTargetUrl()),
                "目标地址格式不正确，需为 http(s)://host[:port][/path]");

        final String zoneId = req.getZoneId().trim();
        final String zoneName = NginxValidation.normalizeDomain(req.getZoneName());
        final String sub = req.getSubdomain() == null ? "" : req.getSubdomain().trim().toLowerCase(Locale.ROOT);
        final String fullDomain = (sub.isEmpty() || "@".equals(sub)) ? zoneName : (sub + "." + zoneName);
        NginxValidation.require(NginxValidation.isValidDomain(fullDomain), "生成的域名格式不正确: " + fullDomain);

        final ProvisionRequest.Dns dns = req.getDns() != null ? req.getDns() : new ProvisionRequest.Dns();
        final ProvisionRequest.Https https = req.getHttps() != null ? req.getHttps() : new ProvisionRequest.Https();

        if (dns.isEnabled()) {
            NginxValidation.require(NginxValidation.isValidIpv4(dns.getIp()), "DNS 记录目标 IP 必须为合法 IPv4 地址");
        }
        if (https.isEnabled() && "EXISTING".equalsIgnoreCase(https.getProvider())) {
            NginxValidation.require(https.getCertificateId() != null, "选择已有证书时必须指定 certificateId");
        }
        if (https.isEnabled() && "CF_ORIGIN".equalsIgnoreCase(https.getProvider())) {
            NginxValidation.require(dns.isEnabled() && dns.isProxied(),
                    "Cloudflare Origin CA 证书仅适用于开启橙色云代理的站点");
        }

        final NginxTask task = taskRegistry.create(NginxTaskRegistry.TYPE_PROVISION,
                "一键反代: " + fullDomain, PROVISION_STEPS);

        taskRegistry.submit(task, new NginxTaskRegistry.TaskBody() {
            @Override
            public void run(NginxTask t) throws Exception {
                runPipeline(t, zoneId, zoneName, fullDomain, req.getTargetUrl().trim(), dns, https,
                        req.isWebsocket(), req.isCfRealIp());
            }
        });
        return task.getId();
    }

    private void runPipeline(NginxTask task, String zoneId, String zoneName, String fullDomain,
                             String targetUrl, ProvisionRequest.Dns dns, ProvisionRequest.Https https,
                             boolean websocket, boolean cfRealIp) throws Exception {
        // 1. precheck
        task.start("precheck", "检查运行环境与上游连通性");
        RuntimeStatus rt = nginxManager.getRuntimeStatus();
        String provider = https.getProvider() == null ? "AUTO" : https.getProvider().trim().toUpperCase(Locale.ROOT);
        boolean needCf = dns.isEnabled() || (https.isEnabled() && !"EXISTING".equals(provider));
        if (needCf) {
            String cfProblem = cloudflareEdgeClient.checkConfigProblem();
            if (cfProblem != null) {
                throw new IllegalStateException(cfProblem);
            }
        }
        String probeNote = probeTargetQuietly(targetUrl);
        if (!rt.isRunning()) {
            task.warn("precheck", "Nginx 当前未运行（配置仍会写入）；" + probeNote);
        } else {
            task.succeed("precheck", probeNote);
        }

        // 2. dns
        if (dns.isEnabled()) {
            task.start("dns", "写入 A 记录 " + fullDomain + " -> " + dns.getIp().trim());
            CloudflareEdgeClient.UpsertResult up = cloudflareEdgeClient.upsertARecord(
                    zoneId, fullDomain, dns.getIp().trim(), dns.isProxied());
            task.succeed("dns", (up.isCreated() ? "已创建" : "已更新") + " A 记录 "
                    + fullDomain + " -> " + dns.getIp().trim()
                    + (dns.isProxied() ? "（橙云代理）" : "（仅 DNS）"));
        } else {
            task.skip("dns", "未启用自动写入 DNS");
        }

        // 3. certificate
        Long certId = null;
        if (https.isEnabled()) {
            task.start("certificate", "准备覆盖 " + fullDomain + " 的证书");
            certId = prepareCertificate(task, zoneName, fullDomain, https, provider);
        } else {
            task.skip("certificate", "未启用 HTTPS");
        }

        // 4. sslMode（仅在橙云 + HTTPS 时检查；权限不足按 WARNING 不阻断流水线）
        if (dns.isEnabled() && dns.isProxied() && https.isEnabled()) {
            task.start("sslMode", "读取 Zone SSL/TLS 加密模式");
            try {
                String mode = cloudflareEdgeClient.getZoneSslMode(zoneId);
                boolean weakMode = "off".equalsIgnoreCase(mode) || "flexible".equalsIgnoreCase(mode);
                if (weakMode && https.isFixSslMode()) {
                    try {
                        cloudflareEdgeClient.setZoneSslMode(zoneId, "strict");
                        task.succeed("sslMode", "已从 " + mode + " 自动调整为 strict（防止重定向循环）");
                    } catch (Exception patchEx) {
                        task.warn("sslMode", "当前模式为 " + mode + "，自动切换为 strict 失败（请手动在 Cloudflare 设为 Full (strict)）："
                                + patchEx.getMessage());
                    }
                } else if (weakMode && https.isForceHttps()) {
                    task.warn("sslMode", "Cloudflare 当前 SSL 模式为 " + mode
                            + " 且站点开启了强制 HTTPS，可能导致 301 重定向循环，建议在 CF 控制台改为 Full (strict)");
                } else {
                    task.succeed("sslMode", "当前模式为 " + mode + "，无需调整");
                }
            } catch (Exception readEx) {
                task.warn("sslMode", "无法读取 Cloudflare SSL 模式（请确认已在 CF 控制台设为 Full (strict)）：" + readEx.getMessage());
            }
        } else {
            task.skip("sslMode", "无需调整 Cloudflare SSL 模式");
        }

        // 5. site
        task.start("site", "保存站点 " + fullDomain);
        ProxyConfigService.UpsertSiteResult siteRes = proxyConfigService.upsertProvisionedSite(
                fullDomain, targetUrl, websocket, cfRealIp,
                https.isEnabled(), certId, https.isForceHttps(),
                dns.isEnabled() && dns.isProxied(), zoneId);
        task.succeed("site", (siteRes.isUpdatedExisting() ? "更新已有站点" : "创建新站点") + " #" + siteRes.getSiteId());

        // 6. reload
        task.start("reload", "渲染配置并重载 Nginx");
        ApplyResult applyRes;
        try {
            applyRes = nginxManager.apply("一键反代: " + fullDomain);
        } catch (NginxApplyException e) {
            throw new IllegalStateException("Nginx 配置校验或重载失败：" + e.summary(), e);
        }
        if (applyRes.isOffline()) {
            task.warn("reload", "配置已写入磁盘，Nginx 当前未运行（待启动后生效）");
        } else {
            task.succeed("reload", "配置已生效（版本 v" + applyRes.getVersion() + "）");
        }

        // 7. verify
        if (applyRes.isApplied()) {
            task.start("verify", "向本机 Nginx 发起回源自检");
            try {
                int port = https.isEnabled() ? 443 : 80;
                int status = NetProbe.rawHttpStatus("127.0.0.1", port, https.isEnabled(), fullDomain, 5000);
                task.succeed("verify", "本机回源响应 HTTP " + status);
            } catch (Exception e) {
                task.warn("verify", "本机回源自检未通过（配置已生效）：" + e.getMessage());
            }
        } else {
            task.skip("verify", "Nginx 未运行，跳过回源自检");
        }

        task.putResult("siteId", siteRes.getSiteId());
        task.putResult("domain", fullDomain);
        task.putResult("url", (https.isEnabled() ? "https://" : "http://") + fullDomain);
    }

    private Long prepareCertificate(NginxTask task, String zoneName, String fullDomain,
                                    ProvisionRequest.Https https, String provider) {
        if ("EXISTING".equals(provider)) {
            SslCertificate cert = sslCertificateRepository.findById(https.getCertificateId())
                    .orElseThrow(() -> new IllegalArgumentException("指定证书不存在: " + https.getCertificateId()));
            String st = NginxSiteMapper.deriveCertStatus(cert);
            NginxValidation.require("VALID".equals(st) || "EXPIRING_SOON".equals(st),
                    "指定证书当前状态不可用：" + st);
            List<String> certDomains = NginxSiteMapper.extractCertDomains(cert);
            NginxValidation.require(DomainMatcher.coversAny(certDomains, fullDomain),
                    "指定证书未覆盖域名 " + fullDomain);
            task.succeed("certificate", "复用指定证书 #" + cert.getId());
            return cert.getId();
        }

        if ("AUTO".equals(provider)) {
            SslCertificate reusable = findBestMatchingCertificate(fullDomain);
            if (reusable != null) {
                task.succeed("certificate", "复用已有证书 #" + reusable.getId() + " (" + reusable.getDomain() + ")");
                return reusable.getId();
            }
            provider = "LETS_ENCRYPT";
        }

        CertificateIssueRequest issueReq = new CertificateIssueRequest();
        List<String> domains = new ArrayList<String>();
        if (https.isWildcard()) {
            domains.add(zoneName);
            domains.add("*." + zoneName);
        } else {
            domains.add(fullDomain);
        }
        issueReq.setDomains(domains);
        issueReq.setProvider("CF_ORIGIN".equals(provider) ? "CF_ORIGIN" : "LETS_ENCRYPT");
        issueReq.setKeyType("EC256");
        issueReq.setAutoRenew("LETS_ENCRYPT".equals(issueReq.getProvider()));

        SslCertificate issued = sslCertificateService.issueForProvision(issueReq, task, "certificate");
        task.succeed("certificate", "已签发证书 #" + issued.getId() + " (" + String.join(", ", domains) + ")");
        return issued.getId();
    }

    private SslCertificate findBestMatchingCertificate(String domain) {
        SslCertificate best = null;
        for (SslCertificate c : sslCertificateRepository.findAll()) {
            String st = NginxSiteMapper.deriveCertStatus(c);
            if (!"VALID".equals(st) && !"EXPIRING_SOON".equals(st)) {
                continue;
            }
            if (!NginxSiteMapper.isCertificateFilesReady(c)) {
                continue;
            }
            if (DomainMatcher.coversAny(NginxSiteMapper.extractCertDomains(c), domain)) {
                if (best == null || (c.getExpireDate() != null && (best.getExpireDate() == null
                        || c.getExpireDate().isAfter(best.getExpireDate())))) {
                    best = c;
                }
            }
        }
        return best;
    }

    private String probeTargetQuietly(String targetUrl) {
        try {
            URI uri = URI.create(targetUrl);
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            Map<String, Object> tcp = NetProbe.tcp(uri.getHost(), port, 3000);
            if (Boolean.TRUE.equals(tcp.get("reachable"))) {
                return "上游可达 (" + tcp.get("latencyMs") + "ms)";
            }
            return "上游暂不可达（" + tcp.get("error") + "），将继续配置";
        } catch (Exception e) {
            return "跳过上游探测";
        }
    }
}
