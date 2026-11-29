package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultFileStore;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import com.doubledimple.ocicommon.vault.VaultMeta;
import com.doubledimple.ociserver.OciServerApplication;
import com.doubledimple.ociserver.config.SpringAppContext;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.doubledimple.ocicommon.utils.IpUtils.getPublicIp2;

/**
 * Two-stage bootstrap &amp; in-process graceful reload coordinator for Data Vault.
 *
 * <ol>
 *   <li>Handles offline CLI commands ({@code --vault-cat}, {@code --vault-decrypt}, {@code --vault-status}).</li>
 *   <li>If Data Vault is enabled and sealed, attempts optional env auto-unlock ({@code OCI_VAULT_PASSWORD} /
 *       {@code OCI_VAULT_KEY_FILE}); otherwise opens {@link VaultSealedGateServer} until unlocked via Web UI.</li>
 *   <li>Launches the main Spring Boot context cleanly.</li>
 *   <li>When the user enables/disables vault encryption or manually seals via Web UI, cleanly closes the Spring
 *       context (releasing H2 locks), runs lossless H2 encryption/decryption migration, and re-enters the loop.</li>
 * </ol>
 */
public final class VaultRuntimeCoordinator {

    private static final Logger log = LoggerFactory.getLogger(VaultRuntimeCoordinator.class);

    public static final String ENV_VAULT_PASSWORD = "OCI_VAULT_PASSWORD";
    public static final String ENV_VAULT_KEY_FILE = "OCI_VAULT_KEY_FILE";

    private VaultRuntimeCoordinator() {
    }

    public static void run(String[] args) {
        // Stage 0: Offline CLI commands (no web server / no Spring Boot)
        int cliExit = VaultCliTool.maybeHandle(args);
        if (cliExit >= 0) {
            System.exit(cliExit);
            return;
        }

        VaultBootstrapConfig config = VaultBootstrapConfig.resolve(args);
        VaultKeyHolder.configureDataDir(config.getDataDir());

        while (true) {
            VaultMeta meta = VaultKeyHolder.reloadMeta();

            // Stage 1: If Vault is enabled & sealed, unlock into RAM before Spring starts
            if (meta.isEnabled() && !VaultKeyHolder.isUnlocked()) {
                boolean envUnlocked = tryUnlockFromEnvironment();
                if (!envUnlocked) {
                    try {
                        VaultSealedGateServer gate = new VaultSealedGateServer(
                                config.getServerPort(),
                                config.getDataDir(),
                                config.getTrustedProxies(),
                                config.isIpWhitelistDisabled());
                        gate.startAndWaitUntilUnlocked();
                        // Brief pause so OS fully releases the listening socket
                        Thread.sleep(200L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        log.error("[Vault] 启动数据保险库解锁门失败: {}", e.getMessage(), e);
                        throw new RuntimeException("启动数据保险库解锁门失败", e);
                    }
                }
            }

            // Stage 2: Boot full Spring Boot application
            final CountDownLatch cycleLatch = new CountDownLatch(1);
            final AtomicBoolean transitionRequested = new AtomicBoolean(false);

            VaultKeyHolder.setTransitionTrigger(new Runnable() {
                @Override
                public void run() {
                    transitionRequested.set(true);
                    cycleLatch.countDown();
                }
            });

            long startTime = System.currentTimeMillis();
            SpringApplication app = new SpringApplication(OciServerApplication.class);
            app.addListeners(new ApplicationListener<ContextClosedEvent>() {
                @Override
                public void onApplicationEvent(ContextClosedEvent event) {
                    cycleLatch.countDown();
                }
            });

            ConfigurableApplicationContext context = app.run(args);
            SpringAppContext.set(context);
            Environment env = context.getEnvironment();
            config = refreshConfigFromEnvironment(config, env);
            VaultKeyHolder.setTransitionInProgress(false);

            printStartupBanner(context, env, startTime);

            // Block main thread until either a vault transition is requested OR context closes externally (SIGTERM)
            try {
                cycleLatch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeContextQuietly(context);
                return;
            }

            VaultKeyHolder.TransitionRequest transition = VaultKeyHolder.pollPendingTransition();
            if (!transitionRequested.get() || transition == null) {
                // Normal external shutdown (SIGTERM / Ctrl+C)
                return;
            }

            // Stage 3: Execute vault state transition safely while H2 is closed
            try {
                // Wait briefly so HTTP response (e.g., recovery key JSON) finishes flushing to browser
                Thread.sleep(750L);
                log.info("[Vault] 正在优雅停止主服务以执行保险库状态切换 ({})...", transition.getAction());
                closeContextQuietly(context);
                // Let H2 MVStore and Tomcat release OS file/socket handles cleanly
                Thread.sleep(450L);

                executeTransition(config, transition);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("[Vault] 保险库状态切换失败: {}", e.getMessage(), e);
            } finally {
                transition.wipe();
                VaultKeyHolder.setTransitionInProgress(false);
            }
        }
    }

    private static void executeTransition(VaultBootstrapConfig config, VaultKeyHolder.TransitionRequest req) {
        VaultKeyHolder.TransitionAction action = req.getAction();
        Path dataDir = config.getDataDir();
        String dbName = config.getDbName();
        Path uploadDir = req.getUploadDir() != null ? req.getUploadDir() : config.getUploadDir();

        if (action == VaultKeyHolder.TransitionAction.SEAL_NOW) {
            VaultKeyHolder.seal();
            log.info("[Vault] 内存密钥已安全清空，即将切换至锁定门禁状态");
            return;
        }

        if (action == VaultKeyHolder.TransitionAction.ENABLE_ENCRYPT_DB) {
            char[] h2Key = req.copyH2FileKey();
            try {
                VaultH2Migrator.encryptDatabase(
                        dataDir, dbName, h2Key, config.getDatasourceUsername(), config.getDatasourcePassword());
                VaultMeta targetMeta = req.getTargetMeta();
                targetMeta.setEnabled(true);
                targetMeta.setH2Encrypted(true);
                VaultMeta.save(dataDir, targetMeta);
                VaultKeyHolder.updateActiveMeta(targetMeta);
                VaultFileStore.hardenPermissions(dataDir);
                log.info("[Vault] 数据保险库已全面启用（H2 整库 AES 加密 + 文件 AES-256-GCM 加密），即将自动重启主服务");
            } catch (Exception e) {
                log.error("[Vault] 开启加密迁移 H2 失败，正在自动回滚已加密文件以保护数据完整性: {}", e.getMessage(), e);
                rollbackFilesToPlaintext(uploadDir);
                try {
                    VaultMeta disabled = VaultMeta.disabledMeta();
                    VaultMeta.save(dataDir, disabled);
                    VaultKeyHolder.updateActiveMeta(disabled);
                } catch (Exception ex) {
                    log.error("[Vault] 回滚元数据失败: {}", ex.getMessage());
                }
            } finally {
                VaultCrypto.wipe(h2Key);
            }
            return;
        }

        if (action == VaultKeyHolder.TransitionAction.DISABLE_DECRYPT_DB) {
            char[] h2Key = req.copyH2FileKey();
            try {
                VaultH2Migrator.decryptDatabase(
                        dataDir, dbName, h2Key, config.getDatasourceUsername(), config.getDatasourcePassword());
                VaultMeta disabled = VaultMeta.disabledMeta();
                VaultMeta.save(dataDir, disabled);
                VaultKeyHolder.updateActiveMeta(disabled);
                log.info("[Vault] 数据保险库已安全关闭（数据库与文件均已无损还原为普通格式），即将自动重启主服务");
            } catch (Exception e) {
                log.error("[Vault] 关闭加密还原 H2 失败，正在自动恢复文件加密态: {}", e.getMessage(), e);
                rollbackFilesToEncrypted(uploadDir);
            } finally {
                VaultCrypto.wipe(h2Key);
            }
        }
    }

    private static void rollbackFilesToPlaintext(Path uploadDir) {
        byte[] fileKey = VaultKeyHolder.copyFileKey();
        if (fileKey == null) {
            return;
        }
        try {
            VaultFileStore.migrateDirectory(uploadDir, false, fileKey);
        } catch (Exception ex) {
            log.error("[Vault] 回滚上传目录文件至明文失败: {}", ex.getMessage());
        } finally {
            VaultCrypto.wipe(fileKey);
        }
    }

    private static void rollbackFilesToEncrypted(Path uploadDir) {
        byte[] fileKey = VaultKeyHolder.copyFileKey();
        if (fileKey == null) {
            return;
        }
        try {
            VaultFileStore.migrateDirectory(uploadDir, true, fileKey);
        } catch (Exception ex) {
            log.error("[Vault] 恢复上传目录文件加密态失败: {}", ex.getMessage());
        } finally {
            VaultCrypto.wipe(fileKey);
        }
    }

    /** Optional env-var auto-unlock (for headless/automated deployments that explicitly opt in). */
    private static boolean tryUnlockFromEnvironment() {
        String rawPwd = System.getenv(ENV_VAULT_PASSWORD);
        if (rawPwd == null || rawPwd.isEmpty()) {
            String keyFile = System.getenv(ENV_VAULT_KEY_FILE);
            if (keyFile != null && !keyFile.trim().isEmpty()) {
                Path p = Paths.get(keyFile.trim());
                if (Files.isRegularFile(p)) {
                    try {
                        rawPwd = new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replaceAll("[\\r\\n]+$", "");
                    } catch (Exception e) {
                        log.warn("[Vault] 读取环境变量 {} 指定文件失败: {}", ENV_VAULT_KEY_FILE, e.getMessage());
                    }
                }
            }
        }
        if (rawPwd == null || rawPwd.isEmpty()) {
            return false;
        }
        char[] chars = rawPwd.toCharArray();
        try {
            boolean ok = VaultKeyHolder.unlockWithSecret(chars, true);
            if (ok) {
                log.info("[Vault] 已通过环境变量自动解锁数据保险库（密钥仅驻留内存）");
            } else {
                log.warn("[Vault] 环境变量提供的主密钥校验失败，将进入手动 Web 解锁模式");
            }
            return ok;
        } finally {
            VaultCrypto.wipe(chars);
        }
    }

    private static VaultBootstrapConfig refreshConfigFromEnvironment(VaultBootstrapConfig fallback, Environment env) {
        if (env == null) {
            return fallback;
        }
        int port = fallback.getServerPort();
        try {
            port = Integer.parseInt(env.getProperty("server.port", String.valueOf(port)));
        } catch (NumberFormatException ignored) {
        }
        String url = env.getProperty("spring.datasource.url", fallback.getDatasourceUrl());
        String user = env.getProperty("spring.datasource.username", fallback.getDatasourceUsername());
        String rawPass = env.getProperty("spring.datasource.password", fallback.getDatasourcePassword());
        // Strip prepended H2 file key if our EnvironmentPostProcessor injected it
        String dbPass = fallback.getDatasourcePassword();
        if (!VaultKeyHolder.isH2Encrypted() && rawPass != null) {
            dbPass = rawPass;
        }
        String uploadPath = env.getProperty("baseFile.filePath", fallback.getUploadDir().toString());
        String trustedProxies = env.getProperty("client-ip.trusted-proxies", fallback.getTrustedProxies());
        boolean ipWlDisabled = Boolean.parseBoolean(
                env.getProperty("ip-whitelist.disable", String.valueOf(fallback.isIpWhitelistDisabled())));
        VaultBootstrapConfig.H2Location loc = VaultBootstrapConfig.parseH2Location(url);
        return new VaultBootstrapConfig(
                port, url, user, dbPass, loc.dataDir, loc.dbName,
                Paths.get(uploadPath).toAbsolutePath().normalize(), trustedProxies, ipWlDisabled);
    }

    private static void closeContextQuietly(ConfigurableApplicationContext context) {
        if (context == null) {
            return;
        }
        try {
            if (context.isActive()) {
                context.close();
            }
        } catch (Exception e) {
            log.warn("[Vault] 关闭 Spring 上下文出现警告: {}", e.getMessage());
        }
    }

    private static void printStartupBanner(ConfigurableApplicationContext context, Environment env, long startTime) {
        String protocol = "http";
        if (env.getProperty("server.ssl.key-store") != null) {
            protocol = "https";
        }
        String serverPort = env.getProperty("server.port", "9856");
        String contextPath = env.getProperty("server.servlet.context-path", "");

        String localIp = "localhost";
        String publicIp = "Unknown";
        try {
            localIp = InetAddress.getLocalHost().getHostAddress();
            publicIp = getPublicIp2();
        } catch (Exception e) {
            log.warn("IP获取失败: {}", e.getMessage());
        }

        double duration = (System.currentTimeMillis() - startTime) / 1000.0;
        String vaultState = VaultKeyHolder.isEnabled()
                ? (VaultKeyHolder.isH2Encrypted() ? "ENABLED (AES-256-GCM + H2 AES)" : "ENABLED (Files Only)")
                : "DISABLED";
        String ipWhitelistState = "DISABLED";
        try {
            IpWhitelistService wl = context.getBean(IpWhitelistService.class);
            if (wl.isEnabledEffective()) {
                ipWhitelistState = "ENABLED (" + wl.getRuleCount() + " rules, Stealth TCP Drop)";
            } else if (wl.isEnabledConfigured() && wl.isEmergencyBypassActive()) {
                ipWhitelistState = "BYPASSED (Emergency Override Active)";
            }
        } catch (Exception ignored) {
        }

        log.info("\n----------------------------------------------------------\n\t"
                        + "Application '{}' is running successfully!\n\t"
                        + "ID: \t\t\t{}\n\t"
                        + "Data Vault: \t{}\n\t"
                        + "IP Whitelist: \t{}\n\t"
                        + "Local Access: \t{}://localhost:{}{}\n\t"
                        + "LAN Access: \t{}://{}:{}{}\n\t"
                        + "Public Access: \t{}://{}:{}{}  <-- (公网访问地址)\n\t"
                        + "Profile(s): \t{}\n\t"
                        + "Startup Time: \t{} seconds\n"
                        + "----------------------------------------------------------",
                env.getProperty("spring.application.name", "OCI-Server"),
                context.getId(),
                vaultState,
                ipWhitelistState,
                protocol, serverPort, contextPath,
                protocol, localIp, serverPort, contextPath,
                protocol, publicIp, serverPort, contextPath,
                env.getActiveProfiles(),
                String.format("%.2f", duration));
    }
}
