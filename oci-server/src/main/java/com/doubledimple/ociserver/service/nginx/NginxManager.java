package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.NginxConfig;
import com.doubledimple.dao.entity.NginxSetting;
import com.doubledimple.dao.entity.NginxStream;
import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.dao.repository.NginxConfigRepository;
import com.doubledimple.dao.repository.NginxSettingRepository;
import com.doubledimple.dao.repository.NginxStreamRepository;
import com.doubledimple.dao.repository.ProxyConfigRepository;
import com.doubledimple.dao.repository.SslCertificateRepository;
import com.doubledimple.ociserver.service.nginx.model.ApplyResult;
import com.doubledimple.ociserver.service.nginx.model.GlobalSettings;
import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import com.doubledimple.ociserver.service.nginx.render.NginxConfigRenderer;
import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.render.RenderResult;
import com.doubledimple.ociserver.service.nginx.render.SiteSpec;
import com.doubledimple.ociserver.service.nginx.render.StreamSpec;
import com.doubledimple.ociserver.service.nginx.runtime.IncludeBackup;
import com.doubledimple.ociserver.service.nginx.runtime.NginxRuntime;
import com.doubledimple.ociserver.service.nginx.runtime.NginxRuntimeResolver;
import com.doubledimple.ociserver.service.nginx.runtime.RuntimeActionResult;
import com.doubledimple.ociserver.service.nginx.runtime.RuntimeStatus;
import com.doubledimple.ociserver.service.nginx.support.LineDiff;
import com.doubledimple.ociserver.service.nginx.support.LogTail;
import com.doubledimple.ociserver.service.nginx.support.NginxJson;
import com.doubledimple.ociserver.service.nginx.support.NginxTimes;
import com.doubledimple.ociserver.service.nginx.support.NginxValidation;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import com.doubledimple.ociserver.service.nginx.task.NginxTaskRegistry;
import com.doubledimple.ociserver.third.dns.CloudflareService;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Nginx 托管核心编排器：负责目录管理、渲染写入、校验回滚、快照历史、全局设置与运行时生命周期。
 */
@Slf4j
@Service
public class NginxManager {

    private static final String KEY_GLOBAL = "nginx.global";
    private static final String KEY_PENDING = "nginx.pending_changes";
    private static final String KEY_LAST_APPLY_AT = "nginx.last_apply_at";
    private static final String KEY_LAST_APPLY_ERROR = "nginx.last_apply_error";

    private static final String[][] INSTALL_STEPS = new String[][]{
            {"detect", "检测环境"},
            {"install", "安装 Nginx"},
            {"configure", "写入托管配置"},
            {"start", "启动服务"},
            {"verify", "验证运行状态"}
    };

    private final ReentrantLock applyLock = new ReentrantLock();

    @Value("${baseFile.filePath:./data/upload/}")
    private String baseFilePath;

    @Resource
    private NginxRuntimeResolver runtimeResolver;

    @Resource
    private NginxConfigRenderer renderer;

    @Resource
    private NginxTaskRegistry taskRegistry;

    @Resource
    private ProxyConfigRepository proxyConfigRepository;

    @Resource
    private NginxStreamRepository nginxStreamRepository;

    @Resource
    private SslCertificateRepository sslCertificateRepository;

    @Resource
    private NginxConfigRepository nginxConfigRepository;

    @Resource
    private NginxSettingRepository nginxSettingRepository;

    @Resource
    private CloudflareService cloudflareService;

    private Path managedDir;

    @PostConstruct
    public void init() {
        Path base = Paths.get(baseFilePath).toAbsolutePath().normalize();
        if (base.getFileName() != null && "upload".equalsIgnoreCase(base.getFileName().toString()) && base.getParent() != null) {
            managedDir = base.getParent().resolve("nginx");
        } else {
            managedDir = base.resolve("nginx");
        }
        // 仅解析路径，不在程序启动时安装 Nginx 或预先创建目录；首次安装/应用配置时再按需创建
    }

    public Path getManagedDir() {
        return managedDir;
    }

    public NginxRuntime getRuntime() {
        return runtimeResolver.getRuntime();
    }

    public String getNginxRoot() {
        return getRuntime().nginxRoot(managedDir);
    }

    public String getMode() {
        return getRuntime().mode();
    }

    public RuntimeStatus getRuntimeStatus() {
        RuntimeStatus status = getRuntime().inspect(managedDir);

        List<ProxyConfig> allSites = proxyConfigRepository.findAll();
        int enabledSites = 0;
        for (ProxyConfig p : allSites) {
            if (p.getConfigStatus() != ProxyConfig.ConfigStatus.DISABLED) {
                enabledSites++;
            }
        }
        status.setSites(allSites.size());
        status.setEnabledSites(enabledSites);

        List<SslCertificate> allCerts = sslCertificateRepository.findAll();
        int expiring = 0;
        for (SslCertificate c : allCerts) {
            String st = NginxSiteMapper.deriveCertStatus(c);
            if ("EXPIRING_SOON".equals(st) || "EXPIRED".equals(st)) {
                expiring++;
            }
        }
        status.setCertificates(allCerts.size());
        status.setExpiringCertificates(expiring);

        status.setPendingChanges("true".equalsIgnoreCase(getSetting(KEY_PENDING)));
        status.setLastApplyAt(emptyToNull(getSetting(KEY_LAST_APPLY_AT)));
        status.setLastApplyError(emptyToNull(getSetting(KEY_LAST_APPLY_ERROR)));
        return status;
    }

    public String startInstall() {
        if (taskRegistry.hasRunning(NginxTaskRegistry.TYPE_INSTALL)) {
            throw new IllegalStateException("已有 Nginx 安装任务正在运行，请稍候");
        }
        final NginxTask task = taskRegistry.create(NginxTaskRegistry.TYPE_INSTALL, "安装 Nginx 服务", INSTALL_STEPS);
        taskRegistry.submit(task, new NginxTaskRegistry.TaskBody() {
            @Override
            public void run(NginxTask t) throws Exception {
                getRuntime().install(managedDir, t, new Runnable() {
                    @Override
                    public void run() {
                        renderAndWriteOfflineFiles();
                    }
                });
                try {
                    apply("安装 Nginx 完成");
                } catch (Exception e) {
                    t.log("初始配置同步提示：" + e.getMessage());
                }
            }
        });
        return task.getId();
    }

    public RuntimeActionResult executeAction(String action) {
        if (action == null) {
            throw new IllegalArgumentException("未知操作");
        }
        String act = action.trim().toLowerCase();
        NginxRuntime rt = getRuntime();
        if ("start".equals(act) || "restart".equals(act)) {
            ensureFilesExistBeforeStart();
        }
        RuntimeActionResult res;
        if ("test".equals(act)) {
            res = rt.test(managedDir);
        } else if ("reload".equals(act)) {
            res = rt.reload(managedDir);
        } else if ("start".equals(act)) {
            res = rt.start(managedDir);
        } else if ("stop".equals(act)) {
            res = rt.stop(managedDir);
        } else if ("restart".equals(act)) {
            res = rt.restart(managedDir);
        } else {
            throw new IllegalArgumentException("不支持的运行时操作: " + action);
        }
        if (res.isOk() && ("start".equals(act) || "restart".equals(act) || "reload".equals(act))) {
            if ("true".equalsIgnoreCase(getSetting(KEY_PENDING))) {
                try {
                    apply("服务启动后自动同步");
                } catch (Exception ignore) {
                    // 保持本次 action 成功结果
                }
            }
        }
        return res;
    }

    /**
     * 从 /ssl/runtime/apply 调用，失败时记录 lastApplyError 后重抛异常。
     */
    public ApplyResult applyExplicit(String reason) {
        try {
            return apply(reason);
        } catch (NginxApplyException e) {
            saveSetting(KEY_LAST_APPLY_ERROR, e.summary());
            throw e;
        }
    }

    /**
     * 核心渲染 + 写入 + 校验 + 重载 + 快照流程。
     * 加入调用方的事务（或自启事务），若 nginx -t / reload 失败则还原磁盘文件并抛出 NginxApplyException 触发 DB 回滚。
     */
    @Transactional
    public ApplyResult apply(String reason) {
        applyLock.lock();
        try {
            try {
                ensureManagedSubdirs();
            } catch (IOException e) {
                throw new IllegalStateException("初始化 Nginx 托管目录失败: " + e.getMessage(), e);
            }

            List<ProxyConfig> sites = proxyConfigRepository.findAll();
            List<NginxStream> streams = nginxStreamRepository.findAll();
            Map<Long, SslCertificate> certMap = loadCertMap();
            GlobalSettings global = getGlobalSettings();

            NginxRuntime runtime = getRuntime();
            RuntimeStatus rtStatus = runtime.inspect(managedDir);

            boolean hasEnabledStreams = false;
            List<StreamSpec> streamSpecs = new ArrayList<StreamSpec>();
            for (NginxStream st : streams) {
                StreamSpec sp = toStreamSpec(st);
                streamSpecs.add(sp);
                if (sp.isEnabled() && !sp.getServers().isEmpty()) {
                    hasEnabledStreams = true;
                }
            }

            RenderContext ctx = buildRenderContext(rtStatus.getVersion(), global,
                    RenderContext.DOCKER.equals(runtime.mode()) || hasEnabledStreams);
            List<SiteSpec> siteSpecs = new ArrayList<SiteSpec>();
            Set<Long> referencedCertIds = new HashSet<Long>();
            for (ProxyConfig p : sites) {
                SslCertificate cert = p.getSslCertificateId() != null ? certMap.get(p.getSslCertificateId()) : null;
                SiteSpec spec = NginxSiteMapper.toSiteSpec(p, cert, runtime.mode(), ctx.getRoot());
                siteSpecs.add(spec);
                if (spec.isEnabled() && spec.isHttpsEnabled() && spec.isCertReady() && spec.getCertificateId() != null) {
                    referencedCertIds.add(spec.getCertificateId());
                }
            }

            RenderResult rendered = renderer.render(ctx, siteSpecs, streamSpecs);
            for (String w : rendered.getWarnings()) {
                log.warn("Nginx 渲染提示: {}", w);
            }

            Map<String, byte[]> diskBackup;
            try {
                // 复制被引用的证书到 managedDir/ssl/<certId>/
                syncCertificatesToManagedDir(referencedCertIds, certMap);
                // 内存备份现有受管文件，失败时完整回退
                diskBackup = snapshotManagedFiles();
            } catch (IOException e) {
                throw new IllegalStateException("同步证书或备份托管文件失败: " + e.getMessage(), e);
            }
            IncludeBackup includeBackup = IncludeBackup.noop();

            try {
                writeRenderedFiles(rendered.getFiles());

                if (rtStatus.isInstalled() && rtStatus.isCanManage()) {
                    includeBackup = runtime.ensureIncludes(managedDir, hasEnabledStreams);
                }

                if (!rtStatus.isInstalled() || !rtStatus.isCanManage() || !rtStatus.isRunning()) {
                    // 即使 Nginx 当前已停止，只要能调用 nginx -t 且改了主配置 include，仍先校验，防止在宿主机留下坏 include
                    if (rtStatus.isInstalled() && rtStatus.isCanManage() && includeBackup.isModified()) {
                        RuntimeActionResult preTest = runtime.test(managedDir);
                        if (!preTest.isOk()) {
                            restoreManagedFiles(diskBackup);
                            runtime.revertIncludes(includeBackup);
                            throw new NginxApplyException("Nginx 配置校验失败", preTest.getOutput());
                        }
                    }
                    Integer ver = saveSnapshotIfChanged(rendered.getFiles(), reason, NginxConfig.ConfigStatus.DRAFT);
                    saveSetting(KEY_PENDING, "true");
                    ApplyResult offline = new ApplyResult();
                    offline.setApplied(false);
                    offline.setOffline(true);
                    offline.setVersion(ver);
                    offline.setOutput(null);
                    return offline;
                }

                RuntimeActionResult testRes = runtime.test(managedDir);
                if (!testRes.isOk()) {
                    restoreManagedFiles(diskBackup);
                    runtime.revertIncludes(includeBackup);
                    throw new NginxApplyException("Nginx 配置校验失败", testRes.getOutput());
                }

                RuntimeActionResult reloadRes = runtime.reload(managedDir);
                if (!reloadRes.isOk()) {
                    restoreManagedFiles(diskBackup);
                    runtime.revertIncludes(includeBackup);
                    throw new NginxApplyException("Nginx 重载失败", reloadRes.getOutput());
                }

                Integer ver = saveSnapshotIfChanged(rendered.getFiles(), reason, NginxConfig.ConfigStatus.APPLIED);
                markEntitiesApplied(sites, streams);
                saveSetting(KEY_PENDING, "false");
                saveSetting(KEY_LAST_APPLY_AT, NginxTimes.format(LocalDateTime.now()));
                saveSetting(KEY_LAST_APPLY_ERROR, "");

                ApplyResult ok = new ApplyResult();
                ok.setApplied(true);
                ok.setOffline(false);
                ok.setVersion(ver);
                ok.setOutput(testRes.getOutput());
                return ok;
            } catch (NginxApplyException e) {
                throw e;
            } catch (Exception e) {
                restoreManagedFiles(diskBackup);
                runtime.revertIncludes(includeBackup);
                throw new IllegalStateException("写入或生效 Nginx 配置失败: " + e.getMessage(), e);
            }
        } finally {
            applyLock.unlock();
        }
    }

    /** 仅按当前 DB 渲染并写盘（不测试/重载，用于安装前生成基础文件） */
    public void renderAndWriteOfflineFiles() {
        applyLock.lock();
        try {
            ensureManagedSubdirs();
            List<ProxyConfig> sites = proxyConfigRepository.findAll();
            List<NginxStream> streams = nginxStreamRepository.findAll();
            Map<Long, SslCertificate> certMap = loadCertMap();
            GlobalSettings global = getGlobalSettings();

            boolean hasEnabledStreams = false;
            List<StreamSpec> streamSpecs = new ArrayList<StreamSpec>();
            for (NginxStream st : streams) {
                StreamSpec sp = toStreamSpec(st);
                streamSpecs.add(sp);
                if (sp.isEnabled() && !sp.getServers().isEmpty()) {
                    hasEnabledStreams = true;
                }
            }
            RenderContext ctx = buildRenderContext(null, global,
                    RenderContext.DOCKER.equals(getMode()) || hasEnabledStreams);
            List<SiteSpec> siteSpecs = new ArrayList<SiteSpec>();
            Set<Long> certIds = new HashSet<Long>();
            for (ProxyConfig p : sites) {
                SslCertificate cert = p.getSslCertificateId() != null ? certMap.get(p.getSslCertificateId()) : null;
                SiteSpec spec = NginxSiteMapper.toSiteSpec(p, cert, getMode(), ctx.getRoot());
                siteSpecs.add(spec);
                if (spec.isEnabled() && spec.isHttpsEnabled() && spec.isCertReady() && spec.getCertificateId() != null) {
                    certIds.add(spec.getCertificateId());
                }
            }
            syncCertificatesToManagedDir(certIds, certMap);
            RenderResult rendered = renderer.render(ctx, siteSpecs, streamSpecs);
            writeRenderedFiles(rendered.getFiles());
        } catch (Exception e) {
            throw new IllegalStateException("生成初始配置文件失败: " + e.getMessage(), e);
        } finally {
            applyLock.unlock();
        }
    }

    public RenderContext buildRenderContext(String version, GlobalSettings global, boolean includeStream) {
        RenderContext ctx = new RenderContext();
        String mode = getMode();
        ctx.setMode(mode);
        ctx.setRoot(getNginxRoot());
        if (RenderContext.HOST.equals(mode)) {
            ctx.setAuthRoot(resolveLocalAuthDir(false).toAbsolutePath().normalize().toString());
        } else {
            ctx.setAuthRoot(getNginxRoot() + "/auth");
        }
        ctx.setVersion(version);
        ctx.setGlobal(global != null ? global : getGlobalSettings());
        ctx.setIncludeStream(includeStream);
        return ctx;
    }

    /**
     * HOST 模式下 worker 进程（www-data/nginx/nobody）通常无权穿越 /root，
     * 因此 Basic Auth 密码文件优先放在 /var/www/oci-start/.auth（与静态站点同根，权限 755/644）；
     * 非 root 或不可写环境（如开发机 macOS）回退到 managedDir/auth。
     */
    private Path resolveLocalAuthDir(boolean createIfMissing) {
        if (RenderContext.HOST.equals(getMode())) {
            Path hostBase = Paths.get(NginxSiteMapper.DEFAULT_HOST_STATIC_BASE);
            Path hostAuth = hostBase.resolve(".auth");
            try {
                if (Files.isDirectory(hostAuth) && Files.isWritable(hostAuth)) {
                    return hostAuth;
                }
                if (createIfMissing) {
                    Files.createDirectories(hostAuth);
                    if (Files.isDirectory(hostAuth) && Files.isWritable(hostAuth)) {
                        chmod755Quietly(hostBase);
                        chmod755Quietly(hostAuth);
                        return hostAuth;
                    }
                } else {
                    // 只读探测（如预览）：若已有可写权限或 /var/www 可写，则展示将要使用的路径，不提前落盘
                    Path probe = Files.exists(hostBase) ? hostBase : hostBase.getParent();
                    if (probe != null && Files.isWritable(probe)) {
                        return hostAuth;
                    }
                }
            } catch (Exception ignore) {
                // 非 root 或只读文件系统回退到 managedDir/auth
            }
        }
        return managedDir.resolve("auth");
    }

    public static void chmod755Quietly(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.setPosixFilePermissions(dir, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE));
        } catch (Exception ignore) {
            // Non-POSIX filesystem
        }
    }

    public static void chmod644Quietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.OTHERS_READ));
        } catch (Exception ignore) {
            // Non-POSIX filesystem
        }
    }

    public List<Map<String, Object>> getConfigFiles() {
        List<Map<String, Object>> files = new ArrayList<Map<String, Object>>();
        if (managedDir == null || !Files.isDirectory(managedDir)) {
            return files;
        }
        Map<String, Path> ordered = new TreeMap<String, Path>();
        collectPublicConfigFiles(managedDir, ordered);
        for (Map.Entry<String, Path> entry : ordered.entrySet()) {
            try {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("name", entry.getKey());
                item.put("path", entry.getValue().toAbsolutePath().normalize().toString());
                item.put("content", new String(Files.readAllBytes(entry.getValue()), StandardCharsets.UTF_8));
                files.add(item);
            } catch (IOException e) {
                log.warn("读取配置文件失败 {}: {}", entry.getValue(), e.getMessage());
            }
        }
        return files;
    }

    public List<Map<String, Object>> getConfigHistory() {
        List<NginxConfig> rows = nginxConfigRepository.findTop50ByOrderByConfigVersionDescIdDesc();
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (NginxConfig row : rows) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", row.getId());
            m.put("version", row.getConfigVersion());
            m.put("createdAt", NginxTimes.format(row.getCreateTime()));
            m.put("current", Boolean.TRUE.equals(row.getIsCurrent()));
            m.put("reason", row.getReason());
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> getConfigHistoryDetail(Long id) {
        NginxConfig row = nginxConfigRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("配置历史记录不存在: " + id));
        Optional<NginxConfig> prevOpt = nginxConfigRepository.findFirstByIdLessThanOrderByIdDesc(id);

        Map<String, String> curFiles = parseSnapshotFiles(row.getConfigContent());
        Map<String, String> prevFiles = prevOpt.isPresent()
                ? parseSnapshotFiles(prevOpt.get().getConfigContent())
                : Collections.<String, String>emptyMap();

        List<Map<String, Object>> fileList = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, String> e : curFiles.entrySet()) {
            Map<String, Object> fm = new LinkedHashMap<String, Object>();
            fm.put("name", e.getKey());
            fm.put("content", e.getValue());
            fileList.add(fm);
        }

        String diff = LineDiff.diff(flattenFiles(prevFiles), flattenFiles(curFiles));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("id", row.getId());
        out.put("version", row.getConfigVersion());
        out.put("createdAt", NginxTimes.format(row.getCreateTime()));
        out.put("reason", row.getReason());
        out.put("files", fileList);
        out.put("diff", diff);
        return out;
    }

    public GlobalSettings getGlobalSettings() {
        String raw = getSetting(KEY_GLOBAL);
        GlobalSettings g = NginxJson.read(raw, GlobalSettings.class);
        if (g == null) {
            g = new GlobalSettings();
        }
        if (g.getMaxBodySize() == null || g.getMaxBodySize().trim().isEmpty()) {
            g.setMaxBodySize("50m");
        }
        if (g.getCfIpRanges() == null || g.getCfIpRanges().isEmpty()) {
            g.setCfIpRanges(new ArrayList<String>(NginxConfigRenderer.DEFAULT_CF_IP_RANGES));
        }
        if (g.getIpDeny() == null) {
            g.setIpDeny(new ArrayList<String>());
        }
        return g;
    }

    @Transactional
    public GlobalSettings updateGlobalSettings(GlobalSettings input) {
        if (input == null) {
            throw new IllegalArgumentException("全局配置不能为空");
        }
        String maxBody = (input.getMaxBodySize() == null || input.getMaxBodySize().trim().isEmpty())
                ? "50m" : input.getMaxBodySize().trim();
        NginxValidation.require(NginxValidation.isValidBodySize(maxBody),
                "最大请求体大小格式不正确（示例：50m、1g）");
        List<String> ipDeny = NginxValidation.normalizeIpList(input.getIpDeny(), "全局 IP 黑名单");

        GlobalSettings current = getGlobalSettings();
        current.setGzip(input.isGzip());
        current.setMaxBodySize(maxBody);
        current.setServerTokens(input.isServerTokens());
        current.setIpDeny(ipDeny);
        // cfIpRanges 与 cfIpUpdatedAt 为只读字段，保留原值

        saveSetting(KEY_GLOBAL, NginxJson.write(current));
        apply("更新全局设置");
        return current;
    }

    @SuppressWarnings("unchecked")
    public GlobalSettings refreshCfIpRanges() {
        Map<String, Object> fetched = cloudflareService.listOfficialIpRanges();
        List<String> merged = new ArrayList<String>();
        Object v4 = fetched.get("ipv4");
        Object v6 = fetched.get("ipv6");
        if (v4 instanceof List) {
            for (Object item : (List<?>) v4) {
                if (item != null && NginxValidation.isValidIpOrCidr(String.valueOf(item))) {
                    merged.add(String.valueOf(item).trim());
                }
            }
        }
        if (v6 instanceof List) {
            for (Object item : (List<?>) v6) {
                if (item != null && NginxValidation.isValidIpOrCidr(String.valueOf(item))) {
                    merged.add(String.valueOf(item).trim());
                }
            }
        }
        if (merged.isEmpty()) {
            merged.addAll(NginxConfigRenderer.DEFAULT_CF_IP_RANGES);
        }
        GlobalSettings current = getGlobalSettings();
        current.setCfIpRanges(merged);
        current.setCfIpUpdatedAt(NginxTimes.format(LocalDateTime.now()));
        saveSetting(KEY_GLOBAL, NginxJson.write(current));
        try {
            apply("刷新 Cloudflare IP 段");
        } catch (NginxApplyException e) {
            throw e;
        } catch (Exception e) {
            log.warn("刷新 CF IP 段后同步配置提示: {}", e.getMessage());
        }
        return current;
    }

    public Map<String, Object> tailGlobalLogs(String type, int lines) {
        int clamped = Math.max(1, Math.min(2000, lines));
        boolean isError = "error".equalsIgnoreCase(type);
        String filename = isError ? "error.log" : "access.log";
        File target = managedDir.resolve("logs").resolve(filename).toFile();
        if (!target.isFile() && RenderContext.HOST.equals(getMode())) {
            File hostFallback = new File("/var/log/nginx/" + filename);
            if (hostFallback.isFile()) {
                target = hostFallback;
            }
        }
        List<String> tailLines;
        try {
            tailLines = LogTail.tail(target, clamped);
        } catch (IOException e) {
            throw new IllegalStateException("读取日志失败: " + e.getMessage(), e);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("lines", tailLines);
        out.put("file", target.getAbsolutePath());
        return out;
    }

    public StreamSpec toStreamSpec(NginxStream entity) {
        StreamSpec sp = new StreamSpec();
        sp.setId(entity.getId() != null ? entity.getId() : 0L);
        sp.setProtocol(entity.getProtocol() != null ? entity.getProtocol() : StreamSpec.TCP);
        sp.setListenPort(entity.getListenPort() != null ? entity.getListenPort() : 0);
        sp.setServers(NginxJson.readList(entity.getServers(), new TypeReference<List<UpstreamServer>>() {
        }));
        sp.setMethod(entity.getMethod() != null ? entity.getMethod() : "ROUND_ROBIN");
        sp.setConnectTimeout(entity.getConnectTimeout() != null ? entity.getConnectTimeout() : 10);
        sp.setProxyTimeout(entity.getProxyTimeout() != null ? entity.getProxyTimeout() : 600);
        sp.setIpAllow(NginxJson.readStrings(entity.getIpAllow()));
        sp.setIpDeny(NginxJson.readStrings(entity.getIpDeny()));
        sp.setEnabled(Boolean.TRUE.equals(entity.getEnabled()));
        return sp;
    }

    private void ensureFilesExistBeforeStart() {
        Path required = RenderContext.DOCKER.equals(getMode())
                ? managedDir.resolve("nginx.conf")
                : managedDir.resolve("oci-http.conf");
        if (!Files.isRegularFile(required)) {
            renderAndWriteOfflineFiles();
        }
    }

    private void ensureManagedSubdirs() throws IOException {
        for (String sub : Arrays.asList("", "sites", "streams", "snippets", "auth", "ssl", "logs", "www")) {
            Path dir = sub.isEmpty() ? managedDir : managedDir.resolve(sub);
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
            }
        }
    }

    private Map<Long, SslCertificate> loadCertMap() {
        Map<Long, SslCertificate> map = new HashMap<Long, SslCertificate>();
        for (SslCertificate c : sslCertificateRepository.findAll()) {
            map.put(c.getId(), c);
        }
        return map;
    }

    private void syncCertificatesToManagedDir(Set<Long> certIds, Map<Long, SslCertificate> certMap) throws IOException {
        for (Long certId : certIds) {
            SslCertificate cert = certMap.get(certId);
            if (cert == null || cert.getCertificatePath() == null || cert.getPrivateKeyPath() == null) {
                continue;
            }
            Path srcCert = Paths.get(cert.getCertificatePath());
            Path srcKey = Paths.get(cert.getPrivateKeyPath());
            if (!Files.isRegularFile(srcCert) || !Files.isRegularFile(srcKey)) {
                continue;
            }
            Path dstDir = managedDir.resolve("ssl").resolve(String.valueOf(certId));
            Files.createDirectories(dstDir);
            Path dstCert = dstDir.resolve("fullchain.pem");
            Path dstKey = dstDir.resolve("privkey.pem");
            Files.write(dstCert, com.doubledimple.ocicommon.vault.VaultFileStore.readDecryptedBytes(srcCert));
            Files.write(dstKey, com.doubledimple.ocicommon.vault.VaultFileStore.readDecryptedBytes(srcKey));
            chmod600Quietly(dstKey);
        }
    }

    public static void chmod600Quietly(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignore) {
            // Non-POSIX filesystem
        }
    }

    private Map<String, byte[]> snapshotManagedFiles() throws IOException {
        Map<String, byte[]> snapshot = new LinkedHashMap<String, byte[]>();
        for (String top : Arrays.asList("nginx.conf", "oci-http.conf", "oci-stream.conf")) {
            Path p = managedDir.resolve(top);
            if (Files.isRegularFile(p)) {
                snapshot.put(top, Files.readAllBytes(p));
            }
        }
        for (String dir : Arrays.asList("snippets", "sites", "streams")) {
            Path sub = managedDir.resolve(dir);
            if (!Files.isDirectory(sub)) {
                continue;
            }
            File[] list = sub.toFile().listFiles();
            if (list == null) {
                continue;
            }
            for (File f : list) {
                if (f.isFile()) {
                    snapshot.put(dir + "/" + f.getName(), Files.readAllBytes(f.toPath()));
                }
            }
        }
        Path authDir = resolveLocalAuthDir(false);
        if (Files.isDirectory(authDir)) {
            File[] list = authDir.toFile().listFiles();
            if (list != null) {
                for (File f : list) {
                    if (f.isFile()) {
                        snapshot.put("auth/" + f.getName(), Files.readAllBytes(f.toPath()));
                    }
                }
            }
        }
        return snapshot;
    }

    private void writeRenderedFiles(Map<String, String> files) throws IOException {
        boolean hasAuthFile = false;
        for (String k : files.keySet()) {
            if (k.startsWith("auth/")) {
                hasAuthFile = true;
                break;
            }
        }
        Path authDir = resolveLocalAuthDir(hasAuthFile);
        for (Map.Entry<String, String> e : files.entrySet()) {
            String key = e.getKey();
            Path target;
            if (key.startsWith("auth/")) {
                String name = key.substring("auth/".length());
                target = authDir.resolve(name).normalize();
                if (!target.startsWith(authDir)) {
                    throw new IllegalArgumentException("非法认证文件路径: " + key);
                }
                Files.createDirectories(authDir);
                Files.write(target, e.getValue().getBytes(StandardCharsets.UTF_8));
                chmod644Quietly(target);
            } else {
                target = managedDir.resolve(key).normalize();
                if (!target.startsWith(managedDir)) {
                    throw new IllegalArgumentException("非法配置文件路径: " + key);
                }
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                Files.write(target, e.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        // 清理已删除或禁用的 site / stream / auth 文件
        cleanupStaleDir(managedDir.resolve("sites"), "sites", ".conf", files.keySet());
        cleanupStaleDir(managedDir.resolve("streams"), "streams", ".conf", files.keySet());
        cleanupStaleDir(authDir, "auth", ".htpasswd", files.keySet());
    }

    private void cleanupStaleDir(Path dir, String prefix, String suffix, Set<String> keepKeys) {
        File[] list = dir.toFile().listFiles();
        if (list == null) {
            return;
        }
        for (File f : list) {
            if (f.isFile() && f.getName().endsWith(suffix)) {
                String rel = prefix + "/" + f.getName();
                if (!keepKeys.contains(rel)) {
                    f.delete();
                }
            }
        }
    }

    private void restoreManagedFiles(Map<String, byte[]> backup) {
        try {
            boolean hasAuthBackup = false;
            for (String k : backup.keySet()) {
                if (k.startsWith("auth/")) {
                    hasAuthBackup = true;
                    break;
                }
            }
            Path authDir = resolveLocalAuthDir(hasAuthBackup);
            // 先移除 backup 中不存在的新文件
            for (String top : Arrays.asList("nginx.conf", "oci-http.conf", "oci-stream.conf")) {
                if (!backup.containsKey(top)) {
                    Files.deleteIfExists(managedDir.resolve(top));
                }
            }
            for (String dir : Arrays.asList("snippets", "sites", "streams")) {
                File[] list = managedDir.resolve(dir).toFile().listFiles();
                if (list != null) {
                    for (File f : list) {
                        if (f.isFile() && !backup.containsKey(dir + "/" + f.getName())) {
                            f.delete();
                        }
                    }
                }
            }
            File[] authList = authDir.toFile().listFiles();
            if (authList != null) {
                for (File f : authList) {
                    if (f.isFile() && !backup.containsKey("auth/" + f.getName())) {
                        f.delete();
                    }
                }
            }
            // 写回所有备份文件
            for (Map.Entry<String, byte[]> e : backup.entrySet()) {
                String key = e.getKey();
                Path p = key.startsWith("auth/")
                        ? authDir.resolve(key.substring("auth/".length()))
                        : managedDir.resolve(key);
                if (p.getParent() != null) {
                    Files.createDirectories(p.getParent());
                }
                Files.write(p, e.getValue());
                if (key.startsWith("auth/")) {
                    chmod644Quietly(p);
                }
            }
        } catch (Exception e) {
            log.error("回滚 Nginx 托管文件失败: {}", e.getMessage());
        }
    }

    private Integer saveSnapshotIfChanged(Map<String, String> allFiles, String reason, NginxConfig.ConfigStatus status) {
        // 快照仅记录非密钥配置文件（排除 auth/*.htpasswd）
        Map<String, String> snapshotMap = new TreeMap<String, String>();
        for (Map.Entry<String, String> e : allFiles.entrySet()) {
            if (!e.getKey().startsWith("auth/")) {
                snapshotMap.put(e.getKey(), e.getValue());
            }
        }
        String contentJson = NginxJson.write(snapshotMap);

        NginxConfig latest = nginxConfigRepository.findFirstByOrderByConfigVersionDesc().orElse(null);
        if (latest != null && contentJson.equals(latest.getConfigContent())) {
            if (status == NginxConfig.ConfigStatus.APPLIED && !Boolean.TRUE.equals(latest.getIsCurrent())) {
                markCurrentSnapshot(latest);
            }
            return latest.getConfigVersion();
        }

        int nextVersion = (latest != null && latest.getConfigVersion() != null) ? latest.getConfigVersion() + 1 : 1;
        NginxConfig cfg = new NginxConfig();
        cfg.setConfigName("v" + nextVersion);
        cfg.setConfigVersion(nextVersion);
        cfg.setConfigContent(contentJson);
        cfg.setConfigStatus(status);
        cfg.setReason(reason);
        cfg.setIsCurrent(status == NginxConfig.ConfigStatus.APPLIED);

        if (status == NginxConfig.ConfigStatus.APPLIED) {
            for (NginxConfig old : nginxConfigRepository.findAllByIsCurrentTrue()) {
                old.setIsCurrent(false);
                nginxConfigRepository.save(old);
            }
        }
        nginxConfigRepository.save(cfg);
        return nextVersion;
    }

    private void markCurrentSnapshot(NginxConfig target) {
        for (NginxConfig old : nginxConfigRepository.findAllByIsCurrentTrue()) {
            if (!old.getId().equals(target.getId())) {
                old.setIsCurrent(false);
                nginxConfigRepository.save(old);
            }
        }
        target.setIsCurrent(true);
        target.setConfigStatus(NginxConfig.ConfigStatus.APPLIED);
        nginxConfigRepository.save(target);
    }

    private void markEntitiesApplied(List<ProxyConfig> sites, List<NginxStream> streams) {
        for (ProxyConfig p : sites) {
            if (p.getConfigStatus() != ProxyConfig.ConfigStatus.DISABLED
                    && p.getConfigStatus() != ProxyConfig.ConfigStatus.APPLIED) {
                p.setConfigStatus(ProxyConfig.ConfigStatus.APPLIED);
                proxyConfigRepository.save(p);
            }
        }
        for (NginxStream s : streams) {
            if (Boolean.TRUE.equals(s.getEnabled()) && !"APPLIED".equals(s.getStatus())) {
                s.setStatus("APPLIED");
                nginxStreamRepository.save(s);
            }
        }
    }

    private void collectPublicConfigFiles(Path root, Map<String, Path> out) {
        for (String top : Arrays.asList("nginx.conf", "oci-http.conf", "oci-stream.conf")) {
            Path p = root.resolve(top);
            if (Files.isRegularFile(p)) {
                out.put(top, p);
            }
        }
        for (String sub : Arrays.asList("snippets", "sites", "streams")) {
            Path dir = root.resolve(sub);
            File[] files = dir.toFile().listFiles();
            if (files == null) {
                continue;
            }
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".conf")) {
                    out.put(sub + "/" + f.getName(), f.toPath());
                }
            }
        }
    }

    private Map<String, String> parseSnapshotFiles(String content) {
        Map<String, String> ordered = new TreeMap<String, String>();
        if (content == null || content.trim().isEmpty()) {
            return ordered;
        }
        if (content.trim().startsWith("{")) {
            try {
                Map<String, String> parsed = NginxJson.MAPPER.readValue(content, new TypeReference<Map<String, String>>() {
                });
                if (parsed != null) {
                    ordered.putAll(parsed);
                    return ordered;
                }
            } catch (Exception ignore) {
                // fallback legacy plain text
            }
        }
        ordered.put("nginx.conf", content);
        return ordered;
    }

    private String flattenFiles(Map<String, String> files) {
        if (files == null || files.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : files.entrySet()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append("=== ").append(e.getKey()).append(" ===\n");
            sb.append(e.getValue() == null ? "" : e.getValue());
            if (e.getValue() != null && !e.getValue().endsWith("\n")) {
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    private String getSetting(String key) {
        return nginxSettingRepository.findBySettingKey(key).map(NginxSetting::getSettingValue).orElse(null);
    }

    private void saveSetting(String key, String value) {
        NginxSetting row = nginxSettingRepository.findBySettingKey(key).orElseGet(NginxSetting::new);
        row.setSettingKey(key);
        row.setSettingValue(value);
        nginxSettingRepository.save(row);
    }

    private static String emptyToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s;
    }
}
