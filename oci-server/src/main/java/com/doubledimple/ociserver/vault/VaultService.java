package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultFileStore;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import com.doubledimple.ocicommon.vault.VaultMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Runtime management service for the Data Vault toggle (Enable / Disable / Rotate Password / Seal / Scan).
 */
@Slf4j
@Service
public class VaultService {

    @Value("${baseFile.filePath:./data/upload/}")
    private String baseFilePath;

    @Value("${spring.datasource.url:jdbc:h2:file:./data/vps_db}")
    private String datasourceUrl;

    private final Object stateLock = new Object();

    public Path resolveUploadDir() {
        return Paths.get(baseFilePath).toAbsolutePath().normalize();
    }

    public Path resolveDataDir() {
        return VaultBootstrapConfig.parseH2Location(datasourceUrl).dataDir;
    }

    public Map<String, Object> getPublicStatus() {
        VaultMeta meta = VaultKeyHolder.getActiveMeta();
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("enabled", VaultKeyHolder.isEnabled());
        map.put("sealed", VaultKeyHolder.isSealed());
        map.put("unlocked", VaultKeyHolder.isUnlocked());
        map.put("h2Encrypted", meta != null && meta.isEnabled() && meta.isH2Encrypted());
        map.put("transitioning", VaultKeyHolder.isTransitionInProgress());
        return map;
    }

    public Map<String, Object> getDetailedStatus(String sessionRsaPublicKey) {
        Path dataDir = resolveDataDir();
        Path uploadDir = resolveUploadDir();
        VaultMeta meta = VaultKeyHolder.getActiveMeta();
        VaultFileStore.ScanReport scan = VaultFileStore.scanDirectory(uploadDir);

        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("enabled", VaultKeyHolder.isEnabled());
        map.put("unlocked", VaultKeyHolder.isUnlocked());
        map.put("sealed", VaultKeyHolder.isSealed());
        map.put("h2Encrypted", meta != null && meta.isEnabled() && meta.isH2Encrypted());
        map.put("envAutoUnlocked", VaultKeyHolder.isEnvAutoUnlocked());
        map.put("unlockedWithRecovery", VaultKeyHolder.isUnlockedWithRecovery());
        map.put("transitioning", VaultKeyHolder.isTransitionInProgress());
        map.put("encryptedFiles", scan.getEncryptedCount());
        map.put("plaintextFiles", scan.getPlaintextCount());
        map.put("dataDir", dataDir.toString());
        map.put("uploadDir", uploadDir.toString());
        map.put("updatedAt", meta != null ? meta.getUpdatedAt() : null);
        map.put("publicKey", sessionRsaPublicKey);
        map.put("cliCatCommand", "java -jar oci-server.jar --vault-cat <文件路径>");
        map.put("cliStatusCommand", "java -jar oci-server.jar --vault-status");
        return map;
    }

    /**
     * Enable Data Vault encryption:
     * <ol>
     *   <li>Generate random 256-bit DEK &amp; one-time Recovery Key.</li>
     *   <li>Install DEK in RAM and atomically encrypt all files under {@code ./data/upload/}.</li>
     *   <li>Schedule graceful context restart to encrypt H2 database in-place and persist metadata.</li>
     * </ol>
     */
    public Map<String, Object> enableVault(String masterPassword) throws Exception {
        synchronized (stateLock) {
            if (VaultKeyHolder.isTransitionInProgress()) {
                throw new IllegalStateException("数据保险库正在切换状态，请稍候完成");
            }
            if (VaultKeyHolder.isEnabled()) {
                throw new IllegalStateException("数据保险库加密已处于开启状态");
            }
            VaultCrypto.validateMasterPassword(masterPassword);

            Path uploadDir = resolveUploadDir();
            byte[] dek = VaultCrypto.generateDek();
            String recoveryKey = VaultCrypto.generateRecoveryKey();
            char[] pwdChars = masterPassword.toCharArray();
            char[] recChars = recoveryKey.toCharArray();
            byte[] fileKey = null;
            char[] h2FileKey = null;

            try {
                byte[] pwdSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
                byte[] recSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
                int iterations = VaultCrypto.DEFAULT_KDF_ITERATIONS;

                VaultMeta targetMeta = new VaultMeta();
                targetMeta.setVersion(VaultMeta.CURRENT_VERSION);
                targetMeta.setEnabled(true);
                targetMeta.setH2Encrypted(true);
                targetMeta.setKdfAlgorithm(VaultCrypto.KDF_ALGORITHM);
                targetMeta.setKdfIterations(iterations);
                targetMeta.setPasswordSalt(Base64.getEncoder().encodeToString(pwdSalt));
                targetMeta.setRecoverySalt(Base64.getEncoder().encodeToString(recSalt));
                targetMeta.setWrappedDekByPassword(VaultCrypto.wrapDekWithPassword(dek, pwdChars, pwdSalt, iterations));
                targetMeta.setWrappedDekByRecovery(VaultCrypto.wrapDekWithRecovery(dek, recChars, recSalt, iterations));

                // Install DEK in RAM so newly encrypted files remain readable immediately
                VaultMeta stagedMeta = new VaultMeta();
                stagedMeta.setVersion(targetMeta.getVersion());
                stagedMeta.setEnabled(true);
                stagedMeta.setH2Encrypted(false); // H2 itself will be encrypted right after context closes
                stagedMeta.setKdfAlgorithm(targetMeta.getKdfAlgorithm());
                stagedMeta.setKdfIterations(targetMeta.getKdfIterations());
                stagedMeta.setPasswordSalt(targetMeta.getPasswordSalt());
                stagedMeta.setRecoverySalt(targetMeta.getRecoverySalt());
                stagedMeta.setWrappedDekByPassword(targetMeta.getWrappedDekByPassword());
                stagedMeta.setWrappedDekByRecovery(targetMeta.getWrappedDekByRecovery());
                VaultKeyHolder.installEnabledVault(dek, stagedMeta);

                fileKey = VaultKeyHolder.copyFileKey();
                h2FileKey = VaultKeyHolder.copyH2FileKey();

                // Encrypt all managed files under ./data/upload/
                VaultFileStore.MigrationReport report = VaultFileStore.migrateDirectory(uploadDir, true, fileKey);
                log.info("[Vault] 已加密上传目录文件: 新增加密 {} 个, 原已加密 {} 个, 跳过 {} 个",
                        report.getConvertedCount(), report.getAlreadyTargetCount(), report.getSkippedCount());

                // Schedule graceful H2 encryption & restart (runs ~750ms after HTTP response flushes)
                VaultKeyHolder.TransitionRequest req = new VaultKeyHolder.TransitionRequest(
                        VaultKeyHolder.TransitionAction.ENABLE_ENCRYPT_DB, h2FileKey, targetMeta, uploadDir);
                VaultKeyHolder.scheduleTransition(req);

                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("success", true);
                result.put("recoveryKey", recoveryKey);
                result.put("encryptedFilesConverted", report.getConvertedCount());
                result.put("restarting", true);
                result.put("message", "请务必妥善保存恢复密钥；系统正在无损加密数据库并自动重连...");
                return result;
            } catch (Exception e) {
                // Roll back files and RAM key if file encryption failed before transition
                if (fileKey != null) {
                    try {
                        VaultFileStore.migrateDirectory(uploadDir, false, fileKey);
                    } catch (Exception ex) {
                        log.error("[Vault] 开启失败回滚文件异常: {}", ex.getMessage());
                    }
                }
                VaultKeyHolder.updateActiveMeta(VaultMeta.disabledMeta());
                throw e;
            } finally {
                VaultCrypto.wipe(dek);
                VaultCrypto.wipe(pwdChars);
                VaultCrypto.wipe(recChars);
                VaultCrypto.wipe(fileKey);
                VaultCrypto.wipe(h2FileKey);
            }
        }
    }

    /**
     * Disable Data Vault encryption cleanly (losslessly restores both files and H2 database to plaintext).
     * Requires verifying the current Master Password or Recovery Key.
     */
    public Map<String, Object> disableVault(String currentSecret) throws Exception {
        synchronized (stateLock) {
            if (VaultKeyHolder.isTransitionInProgress()) {
                throw new IllegalStateException("数据保险库正在切换状态，请稍候完成");
            }
            if (!VaultKeyHolder.isEnabled() || !VaultKeyHolder.isUnlocked()) {
                throw new IllegalStateException("数据保险库当前未开启");
            }
            if (currentSecret == null || currentSecret.isEmpty()) {
                throw new IllegalArgumentException("请输入当前主密钥或恢复密钥以确认关闭");
            }

            char[] secretChars = currentSecret.toCharArray();
            byte[] fileKey = null;
            char[] h2FileKey = null;
            Path uploadDir = resolveUploadDir();
            try {
                if (!VaultKeyHolder.verifySecret(secretChars)) {
                    throw new IllegalArgumentException("主密钥或恢复密钥不正确");
                }
                fileKey = VaultKeyHolder.copyFileKey();
                h2FileKey = VaultKeyHolder.copyH2FileKey();

                // Decrypt all managed files back to plaintext
                VaultFileStore.MigrationReport report = VaultFileStore.migrateDirectory(uploadDir, false, fileKey);
                log.info("[Vault] 已将上传目录文件还原为明文: 还原 {} 个, 原已明文 {} 个",
                        report.getConvertedCount(), report.getAlreadyTargetCount());

                VaultKeyHolder.TransitionRequest req = new VaultKeyHolder.TransitionRequest(
                        VaultKeyHolder.TransitionAction.DISABLE_DECRYPT_DB,
                        h2FileKey,
                        VaultMeta.disabledMeta(),
                        uploadDir);
                VaultKeyHolder.scheduleTransition(req);

                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("success", true);
                result.put("decryptedFilesConverted", report.getConvertedCount());
                result.put("restarting", true);
                result.put("message", "正在无损解密数据库并关闭保险库加密，系统将自动重连...");
                return result;
            } finally {
                VaultCrypto.wipe(secretChars);
                VaultCrypto.wipe(fileKey);
                VaultCrypto.wipe(h2FileKey);
            }
        }
    }

    /**
     * Rotate master password in-place (re-wraps the same DEK with new password &amp; generates a fresh Recovery Key).
     * No restart required!
     */
    public Map<String, Object> rotatePassword(String currentSecret, String newPassword) throws Exception {
        synchronized (stateLock) {
            if (VaultKeyHolder.isTransitionInProgress()) {
                throw new IllegalStateException("数据保险库正在切换状态，请稍候完成");
            }
            if (!VaultKeyHolder.isEnabled() || !VaultKeyHolder.isUnlocked()) {
                throw new IllegalStateException("数据保险库当前未开启");
            }
            if (currentSecret == null || currentSecret.isEmpty()) {
                throw new IllegalArgumentException("请输入当前主密钥或恢复密钥");
            }
            VaultCrypto.validateMasterPassword(newPassword);

            char[] oldChars = currentSecret.toCharArray();
            char[] newChars = newPassword.toCharArray();
            try {
                if (!VaultKeyHolder.verifySecret(oldChars)) {
                    throw new IllegalArgumentException("当前主密钥或恢复密钥不正确");
                }
                String newRecoveryKey = VaultCrypto.generateRecoveryKey();
                VaultMeta rotated = VaultKeyHolder.buildRotatedMeta(newChars, newRecoveryKey);
                VaultMeta.save(resolveDataDir(), rotated);
                VaultKeyHolder.updateActiveMeta(rotated);
                log.info("[Vault] 数据保险库主密钥与恢复密钥已轮换更新");

                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("success", true);
                result.put("recoveryKey", newRecoveryKey);
                result.put("message", "主密钥已更新，同时生成了新的恢复密钥，请妥善保存");
                return result;
            } finally {
                VaultCrypto.wipe(oldChars);
                VaultCrypto.wipe(newChars);
            }
        }
    }

    /** Immediately seal the vault (wipe RAM keys and return to the Sealed Gate screen). */
    public Map<String, Object> sealNow() {
        synchronized (stateLock) {
            if (VaultKeyHolder.isTransitionInProgress()) {
                throw new IllegalStateException("数据保险库正在切换状态，请稍候完成");
            }
            if (!VaultKeyHolder.isEnabled()) {
                throw new IllegalStateException("请先开启数据保险库加密后再执行手动上锁");
            }
            VaultKeyHolder.scheduleTransition(new VaultKeyHolder.TransitionRequest(
                    VaultKeyHolder.TransitionAction.SEAL_NOW, null, null, null));
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("success", true);
            result.put("sealing", true);
            result.put("message", "正在清空内存密钥并进入锁定状态...");
            return result;
        }
    }

    /** Encrypt any newly dropped plaintext files under upload directory and tighten file permissions. */
    public Map<String, Object> encryptPendingFiles() throws Exception {
        synchronized (stateLock) {
            if (!VaultKeyHolder.isEnabled() || !VaultKeyHolder.isUnlocked()) {
                throw new IllegalStateException("数据保险库未处于已解锁状态");
            }
            Path uploadDir = resolveUploadDir();
            byte[] fileKey = VaultKeyHolder.copyFileKey();
            try {
                VaultFileStore.MigrationReport report = VaultFileStore.migrateDirectory(uploadDir, true, fileKey);
                VaultFileStore.hardenPermissions(resolveDataDir());
                VaultFileStore.ScanReport scan = VaultFileStore.scanDirectory(uploadDir);
                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("success", true);
                result.put("convertedCount", report.getConvertedCount());
                result.put("encryptedFiles", scan.getEncryptedCount());
                result.put("plaintextFiles", scan.getPlaintextCount());
                result.put("message", report.getConvertedCount() > 0
                        ? "已完成 " + report.getConvertedCount() + " 个文件的补全加密并加固目录权限"
                        : "所有受管文件均已加密，目录权限已检查加固");
                return result;
            } finally {
                VaultCrypto.wipe(fileKey);
            }
        }
    }
}
