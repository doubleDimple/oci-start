package com.doubledimple.ociserver.service.nginx.impl;

import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.dao.entity.SystemConfig;
import com.doubledimple.dao.repository.ProxyConfigRepository;
import com.doubledimple.dao.repository.SslCertificateRepository;
import com.doubledimple.dao.repository.SystemConfigRepository;
import com.doubledimple.ociserver.pojo.request.nginx.AcmeSettingsRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateIssueRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateUploadRequest;
import com.doubledimple.ociserver.service.nginx.CloudflareEdgeClient;
import com.doubledimple.ociserver.service.nginx.NginxManager;
import com.doubledimple.ociserver.service.nginx.NginxSiteMapper;
import com.doubledimple.ociserver.service.nginx.ProxyConfigService;
import com.doubledimple.ociserver.service.nginx.SslCertificateService;
import com.doubledimple.ociserver.service.nginx.model.CertificateView;
import com.doubledimple.ociserver.service.nginx.support.DomainMatcher;
import com.doubledimple.ociserver.service.nginx.support.NginxTimes;
import com.doubledimple.ociserver.service.nginx.support.NginxValidation;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import com.doubledimple.ociserver.service.nginx.task.NginxTaskRegistry;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.shredzone.acme4j.Account;
import org.shredzone.acme4j.AccountBuilder;
import org.shredzone.acme4j.Authorization;
import org.shredzone.acme4j.Certificate;
import org.shredzone.acme4j.Order;
import org.shredzone.acme4j.Session;
import org.shredzone.acme4j.Status;
import org.shredzone.acme4j.challenge.Dns01Challenge;
import org.shredzone.acme4j.exception.AcmeException;
import org.shredzone.acme4j.util.CSRBuilder;
import org.shredzone.acme4j.util.KeyPairUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import javax.naming.Context;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.security.auth.x500.X500Principal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * SSL 证书管理服务：
 * - Let's Encrypt DNS-01（多域名 + 通配符，基于 Cloudflare DNS，多 TXT 批量写入后统一校验与清理）
 * - Cloudflare Origin CA（15 年，EC256 / RSA2048）
 * - 手动上传 PEM（解析 SAN / 颁发者 / 有效期，私钥签名验签配对检查）
 * - 自动续期（仅 LE，剩余 <30 天，按证书/域名去重不自锁，续期后自动部署到引用站点）
 */
@Slf4j
@Service
public class SslCertificateServiceImpl implements SslCertificateService {

    private static final String LETS_ENCRYPT_URL = "acme://letsencrypt.org";
    private static final String LETS_ENCRYPT_STAGING_URL = "acme://letsencrypt.org/staging";
    private static final String CFG_ACME_EMAIL = "ssl.acme.email";
    private static final String CFG_ACME_STAGING = "ssl.acme.staging";

    private static final String[][] CERT_STEPS = new String[][]{
            {"order", "创建证书订单"},
            {"challenge", "写入 DNS 验证记录"},
            {"propagation", "等待 DNS 传播"},
            {"validate", "ACME 域名校验"},
            {"finalize", "签发证书"},
            {"deploy", "保存并部署"}
    };

    static {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @Resource
    private SslCertificateRepository sslCertificateRepository;

    @Resource
    private ProxyConfigRepository proxyConfigRepository;

    @Resource
    private SystemConfigRepository systemConfigRepository;

    @Resource
    private CloudflareEdgeClient cloudflareEdgeClient;

    @Resource
    private NginxTaskRegistry taskRegistry;

    @Resource
    @Lazy
    private NginxManager nginxManager;

    @Resource
    @Lazy
    private ProxyConfigService proxyConfigService;

    @Value("${baseFile.filePath:./data/upload/}")
    private String basePath;

    @Value("${ssl.staging:false}")
    private boolean defaultStaging;

    /** 正在申请/续期中的证书 ID -> taskId */
    private final ConcurrentHashMap<Long, String> activeCertTasks = new ConcurrentHashMap<Long, String>();
    /** 正在申请/续期中的域名集合（替代旧版跨线程持锁，避免死锁） */
    private final Set<String> inFlightDomains = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private Path certBaseDir;

    @PostConstruct
    public void init() {
        certBaseDir = Paths.get(basePath).toAbsolutePath().normalize().resolve("cert");
        try {
            Files.createDirectories(certBaseDir);
        } catch (IOException e) {
            log.warn("无法创建证书目录 {}: {}", certBaseDir, e.getMessage());
        }
    }

    @Override
    public List<CertificateView> listCertificates() {
        List<SslCertificate> all = sslCertificateRepository.findAll();
        Collections.sort(all, new Comparator<SslCertificate>() {
            @Override
            public int compare(SslCertificate a, SslCertificate b) {
                return Long.compare(b.getId() != null ? b.getId() : 0L, a.getId() != null ? a.getId() : 0L);
            }
        });
        Map<Long, List<ProxyConfig>> usageMap = buildUsageMap();
        List<CertificateView> views = new ArrayList<CertificateView>();
        for (SslCertificate cert : all) {
            views.add(toView(cert, usageMap.get(cert.getId())));
        }
        return views;
    }

    @Override
    public CertificateView getCertificate(Long id) {
        SslCertificate cert = requireCert(id);
        return toView(cert, proxyConfigRepository.findBySslCertificateId(id));
    }

    @Override
    public Map<String, Object> issueCertificate(CertificateIssueRequest req) {
        final PreparedIssue prepared = prepareIssue(req);
        try {
            final NginxTask task = taskRegistry.create(NginxTaskRegistry.TYPE_CERTIFICATE,
                    "申请证书: " + prepared.cert.getDomain(), CERT_STEPS);
            activeCertTasks.put(prepared.cert.getId(), task.getId());

            taskRegistry.submit(task, new NginxTaskRegistry.TaskBody() {
                @Override
                public void run(NginxTask t) throws Exception {
                    executeIssueWorkflow(prepared.cert, prepared.domains, prepared.provider, prepared.keyType, t);
                }
            });

            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("certificate", toView(prepared.cert, Collections.<ProxyConfig>emptyList()));
            res.put("taskId", task.getId());
            return res;
        } catch (RuntimeException e) {
            activeCertTasks.remove(prepared.cert.getId());
            releaseDomains(prepared.domains);
            throw e;
        }
    }

    @Override
    public SslCertificate issueForProvision(CertificateIssueRequest req, final NginxTask parentTask,
                                            final String parentStepKey) {
        final PreparedIssue prepared = prepareIssue(req);
        final NginxTask child;
        try {
            child = taskRegistry.create(NginxTaskRegistry.TYPE_CERTIFICATE,
                    "申请证书: " + prepared.cert.getDomain(), CERT_STEPS);
            activeCertTasks.put(prepared.cert.getId(), child.getId());
        } catch (RuntimeException e) {
            activeCertTasks.remove(prepared.cert.getId());
            releaseDomains(prepared.domains);
            throw e;
        }

        if (parentTask != null && parentStepKey != null) {
            child.setListener(new Consumer<NginxTask>() {
                @Override
                public void accept(NginxTask t) {
                    String running = t.runningStepKey();
                    if (running != null) {
                        String d = t.stepDetail(running);
                        parentTask.detail(parentStepKey, t.stepLabel(running) + (d != null ? "：" + d : ""));
                    }
                }
            });
        }

        taskRegistry.runInline(child, new NginxTaskRegistry.TaskBody() {
            @Override
            public void run(NginxTask t) throws Exception {
                executeIssueWorkflow(prepared.cert, prepared.domains, prepared.provider, prepared.keyType, t);
            }
        });

        if (!NginxTask.SUCCESS.equals(child.getStatus())) {
            throw new IllegalStateException(child.getError() != null ? child.getError() : "证书申请失败");
        }
        return requireCert(prepared.cert.getId());
    }

    @Override
    @Transactional
    public CertificateView uploadCertificate(CertificateUploadRequest req) {
        NginxValidation.require(req != null, "请求不能为空");
        NginxValidation.require(req.getCertPem() != null && !req.getCertPem().trim().isEmpty(), "证书 PEM 不能为空");
        NginxValidation.require(req.getKeyPem() != null && !req.getKeyPem().trim().isEmpty(), "私钥 PEM 不能为空");

        String certPem = req.getCertPem().trim() + "\n";
        String keyPem = req.getKeyPem().trim() + "\n";

        List<X509Certificate> chain = parseCertificateChain(certPem);
        NginxValidation.require(!chain.isEmpty(), "无法解析 PEM 证书内容");
        X509Certificate leaf = chain.get(0);

        PrivateKey privateKey = parsePrivateKey(keyPem);
        verifyKeyMatchesCertificate(leaf, privateKey);

        List<String> domains = extractDomainsFromX509(leaf);
        NginxValidation.require(!domains.isEmpty(), "证书中未包含有效的域名（SAN 或 CN）");

        String issuer = extractIssuerCn(leaf);
        LocalDateTime issueDate = toLocalDateTime(leaf.getNotBefore());
        LocalDateTime expireDate = toLocalDateTime(leaf.getNotAfter());
        String keyType = "EC".equalsIgnoreCase(leaf.getPublicKey().getAlgorithm()) ? "EC256" : "RSA2048";

        SslCertificate cert = new SslCertificate();
        cert.setDomain(domains.get(0));
        cert.setDomains(String.join(",", domains));
        cert.setCertificateType(SslCertificate.CertificateType.UPLOADED);
        cert.setKeyType(keyType);
        cert.setIssuer(issuer);
        cert.setIssueDate(issueDate);
        cert.setExpireDate(expireDate);
        cert.setAutoRenew(false);
        cert.setStatus(expireDate != null && expireDate.isBefore(LocalDateTime.now())
                ? SslCertificate.CertificateStatus.EXPIRED : SslCertificate.CertificateStatus.VALID);
        cert.setLastError(null);
        cert = sslCertificateRepository.saveAndFlush(cert);

        try {
            saveRawPemFiles(cert, certPem, keyPem);
            cert = sslCertificateRepository.saveAndFlush(cert);
        } catch (IOException e) {
            throw new IllegalStateException("保存上传证书文件失败: " + e.getMessage(), e);
        }

        return toView(cert, Collections.<ProxyConfig>emptyList());
    }

    @Override
    public Map<String, Object> renewCertificate(Long certificateId) {
        final SslCertificate cert = requireCert(certificateId);
        NginxValidation.require(cert.getCertificateType() == SslCertificate.CertificateType.LETS_ENCRYPT,
                "仅 Let's Encrypt 证书支持续期");
        String cfProblem = cloudflareEdgeClient.checkConfigProblem();
        if (cfProblem != null) {
            throw new IllegalStateException(cfProblem);
        }

        final List<String> domains = NginxSiteMapper.extractCertDomains(cert);
        reserveDomains(domains);
        try {
            final String keyType = (cert.getKeyType() != null && !cert.getKeyType().trim().isEmpty())
                    ? cert.getKeyType() : "EC256";
            cert.setStatus(SslCertificate.CertificateStatus.PENDING);
            cert.setLastError(null);
            sslCertificateRepository.save(cert);

            final NginxTask task = taskRegistry.create(NginxTaskRegistry.TYPE_CERTIFICATE,
                    "续期证书: " + cert.getDomain(), CERT_STEPS);
            activeCertTasks.put(cert.getId(), task.getId());

            taskRegistry.submit(task, new NginxTaskRegistry.TaskBody() {
                @Override
                public void run(NginxTask t) throws Exception {
                    executeIssueWorkflow(cert, domains, "LETS_ENCRYPT", keyType, t);
                }
            });

            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("taskId", task.getId());
            return res;
        } catch (RuntimeException e) {
            activeCertTasks.remove(cert.getId());
            releaseDomains(domains);
            throw e;
        }
    }

    @Override
    @Transactional
    public void toggleAutoRenew(Long certificateId, boolean enabled) {
        SslCertificate cert = requireCert(certificateId);
        if (enabled && cert.getCertificateType() != SslCertificate.CertificateType.LETS_ENCRYPT) {
            throw new IllegalArgumentException("仅 Let's Encrypt 证书支持自动续期");
        }
        cert.setAutoRenew(enabled);
        sslCertificateRepository.save(cert);
    }

    @Override
    @Transactional
    public void deleteCertificate(Long certificateId) {
        SslCertificate cert = requireCert(certificateId);
        List<ProxyConfig> refs = proxyConfigRepository.findBySslCertificateId(certificateId);
        if (!refs.isEmpty()) {
            List<String> domains = new ArrayList<String>();
            for (ProxyConfig p : refs) {
                domains.add(p.getDomain());
            }
            throw new IllegalStateException("证书正在被以下站点引用，无法删除：" + String.join(", ", domains));
        }

        // 删除磁盘证书目录
        deleteCertFilesQuietly(cert);
        sslCertificateRepository.delete(cert);
    }

    @Override
    public Map<String, Object> downloadCertificate(Long certificateId) throws Exception {
        SslCertificate cert = requireCert(certificateId);
        String certFilePath = cert.getCertificatePath();
        String keyPath = cert.getPrivateKeyPath();
        if (certFilePath == null || !new File(certFilePath).isFile()) {
            throw new IllegalStateException("证书文件不存在");
        }
        if (keyPath == null || !new File(keyPath).isFile()) {
            throw new IllegalStateException("私钥文件不存在");
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            addFileToZip(zos, new File(certFilePath), "fullchain.pem");
            addFileToZip(zos, new File(keyPath), "privkey.pem");
            addReadmeToZip(zos, cert);
        }

        String safeName = cert.getDomain().replace("*", "wildcard").replace(".", "_");
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("content", baos.toByteArray());
        result.put("fileName", safeName + "_ssl_certificate.zip");
        result.put("contentType", "application/zip");
        return result;
    }

    @Override
    public List<CertificateView> matchCertificates(String domain) {
        String norm = NginxValidation.normalizeDomain(domain);
        if (norm == null || norm.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, List<ProxyConfig>> usageMap = buildUsageMap();
        List<CertificateView> out = new ArrayList<CertificateView>();
        for (SslCertificate cert : sslCertificateRepository.findAll()) {
            String st = NginxSiteMapper.deriveCertStatus(cert);
            if (!"VALID".equals(st) && !"EXPIRING_SOON".equals(st)) {
                continue;
            }
            List<String> certDomains = NginxSiteMapper.extractCertDomains(cert);
            if (DomainMatcher.coversAny(certDomains, norm)) {
                out.add(toView(cert, usageMap.get(cert.getId())));
            }
        }
        return out;
    }

    @Override
    public Map<String, Object> getAcmeSettings() {
        String email = systemConfigRepository.findByKey(CFG_ACME_EMAIL).map(SystemConfig::getValue).orElse(null);
        if (email != null && email.trim().isEmpty()) {
            email = null;
        }
        Boolean staging = systemConfigRepository.findByKey(CFG_ACME_STAGING)
                .map(c -> "true".equalsIgnoreCase(c.getValue()))
                .orElse(defaultStaging);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("email", email);
        out.put("staging", staging);
        return out;
    }

    @Override
    @Transactional
    public Map<String, Object> updateAcmeSettings(AcmeSettingsRequest req) {
        NginxValidation.require(req != null, "设置不能为空");
        String email = req.getEmail() == null ? "" : req.getEmail().trim();
        boolean staging = Boolean.TRUE.equals(req.getStaging());
        saveSystemConfig(CFG_ACME_EMAIL, email);
        saveSystemConfig(CFG_ACME_STAGING, String.valueOf(staging));
        return getAcmeSettings();
    }

    @Override
    public void processAutoRenewal() {
        LocalDateTime threshold = LocalDateTime.now().plusDays(30);
        List<SslCertificate> candidates = sslCertificateRepository.findCertificatesForAutoRenewal(threshold);
        if (candidates.isEmpty()) {
            return;
        }
        log.info("自动续期扫描到 {} 张即将到期证书", candidates.size());
        for (SslCertificate cert : candidates) {
            if (cert.getCertificateType() != SslCertificate.CertificateType.LETS_ENCRYPT) {
                continue;
            }
            if (isTaskRunning(cert.getId())) {
                continue;
            }
            try {
                renewCertificate(cert.getId());
                log.info("已提交自动续期任务: certId={}, domain={}", cert.getId(), cert.getDomain());
            } catch (Exception e) {
                log.warn("自动续期跳过 certId={}, domain={}: {}", cert.getId(), cert.getDomain(), e.getMessage());
            }
        }
    }

    // =================== 内部流程 ===================

    private static class PreparedIssue {
        SslCertificate cert;
        List<String> domains;
        String provider;
        String keyType;
    }

    private PreparedIssue prepareIssue(CertificateIssueRequest req) {
        NginxValidation.require(req != null, "证书申请参数不能为空");
        List<String> domains = NginxValidation.normalizeDomains(req.getDomains(), "证书域名");
        NginxValidation.require(!domains.isEmpty(), "至少需要填写 1 个域名");

        String provider = (req.getProvider() == null || req.getProvider().trim().isEmpty())
                ? "LETS_ENCRYPT" : req.getProvider().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require("LETS_ENCRYPT".equals(provider) || "CF_ORIGIN".equals(provider),
                "证书签发方必须为 LETS_ENCRYPT 或 CF_ORIGIN");

        String keyType = (req.getKeyType() == null || req.getKeyType().trim().isEmpty())
                ? "EC256" : req.getKeyType().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require("EC256".equals(keyType) || "RSA2048".equals(keyType),
                "密钥算法仅支持 EC256 或 RSA2048");

        String cfProblem = cloudflareEdgeClient.checkConfigProblem();
        if (cfProblem != null) {
            throw new IllegalStateException(cfProblem);
        }

        String email = (req.getEmail() != null && !req.getEmail().trim().isEmpty())
                ? req.getEmail().trim()
                : (String) getAcmeSettings().get("email");
        if ("LETS_ENCRYPT".equals(provider) && (email == null || email.trim().isEmpty())) {
            email = cloudflareEdgeClient.getConfig().getEmail();
        }

        reserveDomains(domains);
        try {
            SslCertificate cert = new SslCertificate();
            cert.setDomain(domains.get(0));
            cert.setDomains(String.join(",", domains));
            cert.setCertificateType("CF_ORIGIN".equals(provider)
                    ? SslCertificate.CertificateType.CLOUDFLARE : SslCertificate.CertificateType.LETS_ENCRYPT);
            cert.setKeyType(keyType);
            cert.setEmail(email != null && !email.trim().isEmpty() ? email.trim() : null);
            cert.setValidationMethod(SslCertificate.ValidationMethod.DNS);
            cert.setDnsProvider(SslCertificate.DnsProvider.CLOUDFLARE);
            cert.setAutoRenew("LETS_ENCRYPT".equals(provider) && (req.getAutoRenew() == null || Boolean.TRUE.equals(req.getAutoRenew())));
            cert.setStatus(SslCertificate.CertificateStatus.PENDING);
            cert.setLastError(null);
            cert = sslCertificateRepository.saveAndFlush(cert);

            PreparedIssue out = new PreparedIssue();
            out.cert = cert;
            out.domains = domains;
            out.provider = provider;
            out.keyType = keyType;
            return out;
        } catch (RuntimeException e) {
            releaseDomains(domains);
            throw e;
        }
    }

    private void executeIssueWorkflow(SslCertificate cert, List<String> domains, String provider,
                                      String keyType, NginxTask task) throws Exception {
        try {
            if ("CF_ORIGIN".equals(provider)) {
                issueWithCloudflareOrigin(cert, domains, keyType, task);
            } else {
                issueWithLetsEncrypt(cert, domains, keyType, task);
            }
            task.putResult("certificateId", cert.getId());
            task.putResult("domains", domains);
        } catch (Exception e) {
            cert.setStatus(SslCertificate.CertificateStatus.ERROR);
            cert.setLastError(e.getMessage());
            sslCertificateRepository.save(cert);
            try {
                proxyConfigService.syncProxySslStatusByCertificate(cert.getId());
            } catch (Exception ignore) {
                // ignore
            }
            throw e;
        } finally {
            activeCertTasks.remove(cert.getId());
            releaseDomains(domains);
        }
    }

    private void issueWithCloudflareOrigin(SslCertificate cert, List<String> domains, String keyType, NginxTask task)
            throws Exception {
        task.start("order", "生成密钥对与 CSR (" + keyType + ")");
        KeyPair domainKeyPair = createDomainKeyPair(keyType);
        CSRBuilder csrBuilder = new CSRBuilder();
        csrBuilder.addDomains(domains);
        csrBuilder.sign(domainKeyPair);
        StringWriter csrWriter = new StringWriter();
        csrBuilder.write(csrWriter);
        String csrPem = csrWriter.toString();
        task.succeed("order", "CSR 已生成（" + domains.size() + " 个域名）");

        task.skip("challenge", "Cloudflare Origin CA 无需 DNS-01 校验");
        task.skip("propagation", "Cloudflare Origin CA 无需等待传播");
        task.skip("validate", "Cloudflare Origin CA 无需 ACME 校验");

        task.start("finalize", "请求 Cloudflare Origin CA 签发 15 年证书");
        String certPem = cloudflareEdgeClient.createOriginCertificate(domains, keyType, csrPem);
        task.succeed("finalize", "Origin CA 证书已签发");

        task.start("deploy", "保存证书并更新关联站点");
        StringWriter keyWriter = new StringWriter();
        KeyPairUtils.writeKeyPair(domainKeyPair, keyWriter);
        saveAndDeployCertificate(cert, certPem, keyWriter.toString(), task);
        task.succeed("deploy", "证书已保存并就绪");
    }

    private void issueWithLetsEncrypt(SslCertificate cert, List<String> domains, String keyType, NginxTask task)
            throws Exception {
        boolean staging = Boolean.TRUE.equals(getAcmeSettings().get("staging"));
        task.start("order", (staging ? "Let's Encrypt Staging" : "Let's Encrypt 正式环境") + " 创建订单");
        Session session = new Session(staging ? LETS_ENCRYPT_STAGING_URL : LETS_ENCRYPT_URL);
        KeyPair accountKeyPair = loadOrGenerateAccountKeyPair(staging);
        Account account = createOrLoginAccount(session, accountKeyPair, cert.getEmail());
        Order order = account.newOrder().domains(domains).create();
        task.succeed("order", "订单已创建，共 " + order.getAuthorizations().size() + " 项授权");

        List<PendingDnsChallenge> pending = new ArrayList<PendingDnsChallenge>();
        try {
            task.start("challenge", "写入 Cloudflare DNS TXT 记录");
            for (Authorization auth : order.getAuthorizations()) {
                if (auth.getStatus() == Status.VALID) {
                    task.log("授权已有效，跳过：" + auth.getIdentifier().getDomain());
                    continue;
                }
                Dns01Challenge ch = auth.findChallenge(Dns01Challenge.TYPE);
                if (ch == null) {
                    throw new AcmeException("ACME 未提供 DNS-01 校验方式: " + auth.getIdentifier().getDomain());
                }
                String baseDomain = auth.getIdentifier().getDomain();
                String recordName = "_acme-challenge." + baseDomain;
                String digest = ch.getDigest();
                CloudflareEdgeClient.TxtRecordRef ref = cloudflareEdgeClient.addAcmeTxtRecord(baseDomain, recordName, digest);
                pending.add(new PendingDnsChallenge(ch, ref, digest));
                task.log("已添加 TXT 记录: " + recordName);
            }
            task.succeed("challenge", pending.isEmpty() ? "所有授权已缓存有效" : "已写入 " + pending.size() + " 条 TXT 记录");

            if (pending.isEmpty()) {
                task.skip("propagation", "无需等待传播");
                task.skip("validate", "所有授权已有效");
            } else {
                task.start("propagation", "等待公共 DNS (8.8.8.8 / 1.1.1.1) 同步");
                waitForAllDnsPropagation(pending, task);
                task.succeed("propagation", "DNS TXT 记录已生效");

                task.start("validate", "触发 ACME DNS-01 校验");
                for (PendingDnsChallenge p : pending) {
                    p.challenge.trigger();
                }
                waitForAllChallenges(pending, task);
                task.succeed("validate", "全部域名校验通过");
            }
        } finally {
            for (PendingDnsChallenge p : pending) {
                cloudflareEdgeClient.deleteDnsRecordQuietly(p.ref.getZoneId(), p.ref.getRecordId());
            }
            if (!pending.isEmpty()) {
                task.log("已清理 " + pending.size() + " 条临时 TXT 验证记录");
            }
        }

        task.start("finalize", "提交 CSR 并等待签发 (" + keyType + ")");
        KeyPair domainKeyPair = createDomainKeyPair(keyType);
        CSRBuilder csrBuilder = new CSRBuilder();
        csrBuilder.addDomains(domains);
        csrBuilder.sign(domainKeyPair);
        order.execute(csrBuilder.getEncoded());
        waitForOrderCompletion(order, task);
        Certificate acmeCert = order.getCertificate();
        if (acmeCert == null) {
            throw new AcmeException("ACME 订单已完成但未返回证书");
        }
        StringWriter certWriter = new StringWriter();
        acmeCert.writeCertificate(certWriter);
        StringWriter keyWriter = new StringWriter();
        KeyPairUtils.writeKeyPair(domainKeyPair, keyWriter);
        task.succeed("finalize", "证书已签发");

        task.start("deploy", "保存证书并部署到 Nginx");
        saveAndDeployCertificate(cert, certWriter.toString(), keyWriter.toString(), task);
        task.succeed("deploy", "证书已保存并完成部署");
    }

    private void saveAndDeployCertificate(SslCertificate cert, String certPem, String keyPem, NginxTask task)
            throws IOException {
        saveRawPemFiles(cert, certPem, keyPem);

        List<X509Certificate> chain = parseCertificateChain(certPem);
        if (!chain.isEmpty()) {
            X509Certificate leaf = chain.get(0);
            cert.setIssuer(extractIssuerCn(leaf));
            cert.setIssueDate(toLocalDateTime(leaf.getNotBefore()));
            cert.setExpireDate(toLocalDateTime(leaf.getNotAfter()));
        } else {
            cert.setIssueDate(LocalDateTime.now());
            cert.setExpireDate(LocalDateTime.now().plusDays(90));
        }
        cert.setStatus(SslCertificate.CertificateStatus.VALID);
        cert.setLastError(null);
        sslCertificateRepository.saveAndFlush(cert);

        proxyConfigService.syncProxySslStatusByCertificate(cert.getId());

        // 若有启用站点引用该证书，自动触发 Nginx 生效
        List<ProxyConfig> refs = proxyConfigRepository.findBySslCertificateId(cert.getId());
        boolean usedByEnabledSite = false;
        for (ProxyConfig p : refs) {
            if (p.getConfigStatus() != ProxyConfig.ConfigStatus.DISABLED && Boolean.TRUE.equals(p.getEnableSsl())) {
                usedByEnabledSite = true;
                break;
            }
        }
        if (usedByEnabledSite) {
            try {
                nginxManager.apply("证书更新: " + cert.getDomain());
                task.log("已自动同步新证书到 Nginx");
            } catch (Exception e) {
                task.log("自动重载 Nginx 提示（证书已成功保存）：" + e.getMessage());
            }
        }
    }

    private void saveRawPemFiles(SslCertificate cert, String certPem, String keyPem) throws IOException {
        Path dir = certBaseDir.resolve("cert-" + cert.getId());
        Files.createDirectories(dir);
        Path certFile = dir.resolve("fullchain.pem");
        Path keyFile = dir.resolve("privkey.pem");
        com.doubledimple.ocicommon.vault.VaultFileStore.writeString(certFile, certPem);
        com.doubledimple.ocicommon.vault.VaultFileStore.writeString(keyFile, keyPem);
        NginxManager.chmod600Quietly(keyFile);
        cert.setCertificatePath(certFile.toString());
        cert.setPrivateKeyPath(keyFile.toString());
    }

    private KeyPair createDomainKeyPair(String keyType) {
        if ("EC256".equalsIgnoreCase(keyType)) {
            return KeyPairUtils.createECKeyPair("secp256r1");
        }
        return KeyPairUtils.createKeyPair(2048);
    }

    private KeyPair loadOrGenerateAccountKeyPair(boolean staging) throws IOException {
        Path keyFile = Paths.get(basePath).toAbsolutePath().normalize()
                .resolve(staging ? "acme-account-staging.key" : "account.key");
        if (keyFile.getParent() != null) {
            Files.createDirectories(keyFile.getParent());
        }
        if (Files.isRegularFile(keyFile)) {
            String pem = com.doubledimple.ocicommon.vault.VaultFileStore.readDecryptedString(keyFile);
            try (java.io.StringReader sr = new java.io.StringReader(pem)) {
                return KeyPairUtils.readKeyPair(sr);
            }
        }
        KeyPair kp = KeyPairUtils.createKeyPair(2048);
        java.io.StringWriter sw = new java.io.StringWriter();
        KeyPairUtils.writeKeyPair(kp, sw);
        com.doubledimple.ocicommon.vault.VaultFileStore.writeString(keyFile, sw.toString());
        NginxManager.chmod600Quietly(keyFile);
        return kp;
    }

    private Account createOrLoginAccount(Session session, KeyPair accountKeyPair, String email) throws AcmeException {
        try {
            return new AccountBuilder().useKeyPair(accountKeyPair).onlyExisting().create(session);
        } catch (AcmeException e) {
            AccountBuilder builder = new AccountBuilder()
                    .useKeyPair(accountKeyPair)
                    .agreeToTermsOfService();
            if (email != null && !email.trim().isEmpty()) {
                builder.addContact("mailto:" + email.trim());
            }
            return builder.create(session);
        }
    }

    private void waitForAllDnsPropagation(List<PendingDnsChallenge> pending, NginxTask task) throws InterruptedException {
        int maxAttempts = 24;
        long intervalMs = 10000L;
        String[] resolvers = new String[]{"dns://8.8.8.8", "dns://1.1.1.1"};

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            boolean allMatched = true;
            for (PendingDnsChallenge p : pending) {
                if (!isTxtVisible(p.ref.getRecordName(), p.digest, resolvers)) {
                    allMatched = false;
                    break;
                }
            }
            if (allMatched) {
                return;
            }
            task.detail("propagation", "等待 DNS 传播 (" + attempt + "/" + maxAttempts + ")");
            if (attempt < maxAttempts) {
                Thread.sleep(intervalMs);
            }
        }
        task.log("DNS 传播等待超时，继续尝试触发 ACME 校验");
    }

    private boolean isTxtVisible(String recordName, String expectedDigest, String[] resolvers) {
        for (String resolver : resolvers) {
            Hashtable<String, String> env = new Hashtable<String, String>();
            env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
            env.put(Context.PROVIDER_URL, resolver);
            env.put("com.sun.jndi.dns.timeout.initial", "3000");
            env.put("com.sun.jndi.dns.timeout.retries", "2");
            DirContext ctx = null;
            try {
                ctx = new InitialDirContext(env);
                Attributes attrs = ctx.getAttributes(recordName, new String[]{"TXT"});
                Attribute txt = attrs.get("TXT");
                if (txt != null) {
                    for (int i = 0; i < txt.size(); i++) {
                        String val = String.valueOf(txt.get(i)).replace("\"", "").trim();
                        if (val.contains(expectedDigest)) {
                            return true;
                        }
                    }
                }
            } catch (Exception ignore) {
                // continue next resolver
            } finally {
                if (ctx != null) {
                    try {
                        ctx.close();
                    } catch (Exception ignore) {
                        // ignore
                    }
                }
            }
        }
        return false;
    }

    private void waitForAllChallenges(List<PendingDnsChallenge> pending, NginxTask task) throws Exception {
        int maxAttempts = 30;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            boolean allValid = true;
            for (PendingDnsChallenge p : pending) {
                if (p.challenge.getStatus() == Status.VALID) {
                    continue;
                }
                p.challenge.update();
                if (p.challenge.getStatus() == Status.INVALID) {
                    throw new AcmeException("ACME DNS-01 校验失败 (" + p.ref.getRecordName() + "): "
                            + p.challenge.getError());
                }
                if (p.challenge.getStatus() != Status.VALID) {
                    allValid = false;
                }
            }
            if (allValid) {
                return;
            }
            task.detail("validate", "等待 ACME 校验 (" + attempt + "/" + maxAttempts + ")");
            Thread.sleep(5000L);
        }
        throw new AcmeException("ACME DNS-01 校验超时");
    }

    private void waitForOrderCompletion(Order order, NginxTask task) throws Exception {
        int maxAttempts = 30;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            order.update();
            if (order.getStatus() == Status.VALID) {
                return;
            }
            if (order.getStatus() == Status.INVALID) {
                throw new AcmeException("ACME 证书订单失败: " + order.getError());
            }
            task.detail("finalize", "等待签发 (" + attempt + "/" + maxAttempts + ")");
            Thread.sleep(5000L);
        }
        throw new AcmeException("等待 ACME 签发证书超时");
    }

    private void reserveDomains(List<String> domains) {
        List<String> acquired = new ArrayList<String>();
        for (String d : domains) {
            String key = d.toLowerCase(Locale.ROOT);
            if (!inFlightDomains.add(key)) {
                releaseDomains(acquired);
                throw new IllegalStateException("域名 " + d + " 正在申请或续期证书中，请稍候");
            }
            acquired.add(key);
        }
    }

    private void releaseDomains(List<String> domains) {
        if (domains == null) {
            return;
        }
        for (String d : domains) {
            inFlightDomains.remove(d.toLowerCase(Locale.ROOT));
        }
    }

    private boolean isTaskRunning(Long certId) {
        String tid = activeCertTasks.get(certId);
        if (tid == null) {
            return false;
        }
        NginxTask task = taskRegistry.get(tid);
        return task != null && NginxTask.RUNNING.equals(task.getStatus());
    }

    // =================== X.509 / PEM 工具 ===================

    public static List<X509Certificate> parseCertificateChain(String certPem) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends java.security.cert.Certificate> certs =
                    cf.generateCertificates(new ByteArrayInputStream(certPem.getBytes(StandardCharsets.UTF_8)));
            List<X509Certificate> out = new ArrayList<X509Certificate>();
            for (java.security.cert.Certificate c : certs) {
                if (c instanceof X509Certificate) {
                    out.add((X509Certificate) c);
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalArgumentException("证书 PEM 格式不正确: " + e.getMessage(), e);
        }
    }

    public static PrivateKey parsePrivateKey(String keyPem) {
        try (PEMParser parser = new PEMParser(new StringReader(keyPem))) {
            Object obj = parser.readObject();
            if (obj == null) {
                throw new IllegalArgumentException("无法解析私钥 PEM 内容");
            }
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
            if (obj instanceof PEMKeyPair) {
                return converter.getKeyPair((PEMKeyPair) obj).getPrivate();
            }
            if (obj instanceof PrivateKeyInfo) {
                return converter.getPrivateKey((PrivateKeyInfo) obj);
            }
            throw new IllegalArgumentException("不支持的私钥格式（请提供未加密的 RSA 或 EC PEM 私钥）: "
                    + obj.getClass().getSimpleName());
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("解析私钥 PEM 失败: " + e.getMessage(), e);
        }
    }

    public static void verifyKeyMatchesCertificate(X509Certificate leaf, PrivateKey privateKey) {
        try {
            String pubAlg = leaf.getPublicKey().getAlgorithm();
            String sigAlg;
            if ("RSA".equalsIgnoreCase(pubAlg)) {
                sigAlg = "SHA256withRSA";
            } else if ("EC".equalsIgnoreCase(pubAlg) || "ECDSA".equalsIgnoreCase(pubAlg)) {
                sigAlg = "SHA256withECDSA";
            } else {
                throw new IllegalArgumentException("不支持的证书公钥算法: " + pubAlg);
            }
            byte[] nonce = new byte[32];
            new SecureRandom().nextBytes(nonce);
            Signature signer = Signature.getInstance(sigAlg);
            signer.initSign(privateKey);
            signer.update(nonce);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance(sigAlg);
            verifier.initVerify(leaf.getPublicKey());
            verifier.update(nonce);
            if (!verifier.verify(sig)) {
                throw new IllegalArgumentException("证书与私钥不匹配");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("证书与私钥不匹配: " + e.getMessage(), e);
        }
    }

    public static List<String> extractDomainsFromX509(X509Certificate leaf) {
        Set<String> domains = new LinkedHashSet<String>();
        try {
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> entry : sans) {
                    if (entry != null && entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0))) {
                        String d = NginxValidation.normalizeDomain(String.valueOf(entry.get(1)));
                        if (d != null && !d.isEmpty()) {
                            domains.add(d);
                        }
                    }
                }
            }
        } catch (Exception ignore) {
            // fallback to subject CN
        }
        if (domains.isEmpty()) {
            String cn = extractRdnValue(leaf.getSubjectX500Principal(), "CN");
            String norm = NginxValidation.normalizeDomain(cn);
            if (norm != null && !norm.isEmpty()) {
                domains.add(norm);
            }
        }
        return new ArrayList<String>(domains);
    }

    public static String extractIssuerCn(X509Certificate leaf) {
        String cn = extractRdnValue(leaf.getIssuerX500Principal(), "CN");
        if (cn != null && !cn.isEmpty()) {
            return cn;
        }
        String org = extractRdnValue(leaf.getIssuerX500Principal(), "O");
        return org != null ? org : leaf.getIssuerX500Principal().getName();
    }

    private static String extractRdnValue(X500Principal principal, String key) {
        if (principal == null) {
            return null;
        }
        try {
            LdapName ldap = new LdapName(principal.getName(X500Principal.RFC2253));
            for (Rdn rdn : ldap.getRdns()) {
                if (key.equalsIgnoreCase(rdn.getType())) {
                    return String.valueOf(rdn.getValue());
                }
            }
        } catch (Exception ignore) {
            // ignore
        }
        return null;
    }

    private static LocalDateTime toLocalDateTime(java.util.Date date) {
        return date == null ? null : date.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    private CertificateView toView(SslCertificate cert, List<ProxyConfig> usedByList) {
        CertificateView v = new CertificateView();
        v.setId(cert.getId());
        List<String> domains = NginxSiteMapper.extractCertDomains(cert);
        v.setDomain(domains.isEmpty() ? cert.getDomain() : domains.get(0));
        v.setDomains(domains);
        v.setType(cert.getCertificateType() != null ? cert.getCertificateType().name() : null);
        v.setKeyType(cert.getKeyType());
        v.setStatus(NginxSiteMapper.deriveCertStatus(cert));
        v.setIssuer(cert.getIssuer());
        v.setIssueDate(NginxTimes.format(cert.getIssueDate()));
        v.setExpireDate(NginxTimes.format(cert.getExpireDate()));
        v.setDaysLeft(NginxSiteMapper.computeDaysLeft(cert));
        v.setAutoRenew(Boolean.TRUE.equals(cert.getAutoRenew()));
        v.setEmail(cert.getEmail());
        v.setLastError(cert.getLastError());

        String tid = activeCertTasks.get(cert.getId());
        if (tid != null) {
            NginxTask t = taskRegistry.get(tid);
            v.setTaskId(t != null && NginxTask.RUNNING.equals(t.getStatus()) ? tid : null);
        }

        List<Map<String, Object>> used = new ArrayList<Map<String, Object>>();
        if (usedByList != null) {
            for (ProxyConfig p : usedByList) {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("id", p.getId());
                item.put("domain", p.getDomain());
                used.add(item);
            }
        }
        v.setUsedBy(used);
        v.setCreateTime(NginxTimes.format(cert.getCreateTime()));
        v.setUpdateTime(NginxTimes.format(cert.getUpdateTime()));
        return v;
    }

    private Map<Long, List<ProxyConfig>> buildUsageMap() {
        Map<Long, List<ProxyConfig>> map = new LinkedHashMap<Long, List<ProxyConfig>>();
        for (ProxyConfig p : proxyConfigRepository.findAll()) {
            if (p.getSslCertificateId() != null) {
                List<ProxyConfig> list = map.get(p.getSslCertificateId());
                if (list == null) {
                    list = new ArrayList<ProxyConfig>();
                    map.put(p.getSslCertificateId(), list);
                }
                list.add(p);
            }
        }
        return map;
    }

    private SslCertificate requireCert(Long id) {
        return sslCertificateRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("证书不存在: " + id));
    }

    private void saveSystemConfig(String key, String value) {
        SystemConfig cfg = systemConfigRepository.findByKey(key).orElseGet(SystemConfig::new);
        cfg.setKey(key);
        cfg.setValue(value);
        systemConfigRepository.save(cfg);
    }

    private void deleteCertFilesQuietly(SslCertificate cert) {
        try {
            Path idDir = certBaseDir.resolve("cert-" + cert.getId());
            if (Files.isDirectory(idDir)) {
                deleteDirectory(idDir.toFile());
            }
            if (cert.getCertificatePath() != null) {
                Path p = Paths.get(cert.getCertificatePath()).toAbsolutePath().normalize().getParent();
                if (p != null && p.startsWith(certBaseDir) && Files.isDirectory(p)) {
                    deleteDirectory(p.toFile());
                }
            }
            Path managedSslDir = nginxManager.getManagedDir().resolve("ssl").resolve(String.valueOf(cert.getId()));
            if (Files.isDirectory(managedSslDir)) {
                deleteDirectory(managedSslDir.toFile());
            }
        } catch (Exception e) {
            log.warn("删除证书本地文件失败: {}", e.getMessage());
        }
    }

    private void deleteDirectory(File dir) {
        File[] list = dir.listFiles();
        if (list != null) {
            for (File f : list) {
                if (f.isDirectory()) {
                    deleteDirectory(f);
                } else {
                    f.delete();
                }
            }
        }
        dir.delete();
    }

    private void addFileToZip(ZipOutputStream zos, File file, String entryName) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName));
        try (java.io.InputStream fis = com.doubledimple.ocicommon.vault.VaultFileStore.openDecryptedStream(file.toPath())) {
            byte[] buffer = new byte[4096];
            int length;
            while ((length = fis.read(buffer)) > 0) {
                zos.write(buffer, 0, length);
            }
        }
        zos.closeEntry();
    }

    private void addReadmeToZip(ZipOutputStream zos, SslCertificate cert) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("SSL Certificate Package\n");
        sb.append("========================\n\n");
        sb.append("Domains: ").append(String.join(", ", NginxSiteMapper.extractCertDomains(cert))).append("\n");
        sb.append("Type: ").append(cert.getCertificateType()).append("\n");
        sb.append("Issuer: ").append(cert.getIssuer()).append("\n");
        sb.append("Issue Date: ").append(NginxTimes.format(cert.getIssueDate())).append("\n");
        sb.append("Expire Date: ").append(NginxTimes.format(cert.getExpireDate())).append("\n\n");
        sb.append("Files:\n- fullchain.pem\n- privkey.pem\n");
        zos.putNextEntry(new ZipEntry("README.txt"));
        zos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static class PendingDnsChallenge {
        final Dns01Challenge challenge;
        final CloudflareEdgeClient.TxtRecordRef ref;
        final String digest;

        PendingDnsChallenge(Dns01Challenge challenge, CloudflareEdgeClient.TxtRecordRef ref, String digest) {
            this.challenge = challenge;
            this.ref = ref;
            this.digest = digest;
        }
    }
}
