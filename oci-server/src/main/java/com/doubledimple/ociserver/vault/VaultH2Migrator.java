package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultFileStore;
import org.h2.tools.ChangeFileEncryption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;

/**
 * Lossless in-place H2 database encryption / decryption migrator.
 *
 * <p>Must be invoked when the H2 database is NOT open (i.e., after Spring context &amp; Druid pool close).
 * Creates a backup prior to conversion, verifies connectivity via {@code SELECT 1} after conversion,
 * and rolls back automatically on any error.</p>
 */
public final class VaultH2Migrator {

    private static final Logger log = LoggerFactory.getLogger(VaultH2Migrator.class);

    private VaultH2Migrator() {
    }

    /** Returns true if the H2 MVStore file starts with plaintext header ("H:2," or "H:3,"). */
    public static boolean isPlaintextH2File(Path mvDbFile) {
        if (mvDbFile == null || !Files.isRegularFile(mvDbFile)) {
            return false;
        }
        try {
            if (Files.size(mvDbFile) < 16) {
                return false;
            }
            byte[] head = new byte[4];
            try (InputStream in = Files.newInputStream(mvDbFile)) {
                int n = in.read(head);
                if (n < 4) {
                    return false;
                }
            }
            String prefix = new String(head, StandardCharsets.US_ASCII);
            return "H:2,".equals(prefix) || "H:3,".equals(prefix);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Encrypt an existing plaintext H2 database in-place using H2 native AES file encryption.
     * Existing data and tables are preserved 100%.
     */
    public static void encryptDatabase(
            Path dataDir,
            String dbName,
            char[] h2FileKey,
            String dbUser,
            String dbPass) throws Exception {
        Path normalizedDir = dataDir.toAbsolutePath().normalize();
        Path mvDb = normalizedDir.resolve(dbName + ".mv.db");
        Path traceDb = normalizedDir.resolve(dbName + ".trace.db");
        Path backup = normalizedDir.resolve(dbName + ".mv.db.vault-bak");

        // Always wipe plaintext SQL trace log when enabling encryption
        VaultFileStore.secureDelete(traceDb);

        if (!Files.isRegularFile(mvDb)) {
            log.info("[Vault] 未发现现有 H2 数据库文件 ({})，将在首次启动时直接以 AES 加密方式创建", mvDb);
            return;
        }
        if (!isPlaintextH2File(mvDb)) {
            log.info("[Vault] 检测到 H2 数据库 ({}) 已处于加密状态，校验连接中...", mvDb.getFileName());
            verifyConnection(normalizedDir, dbName, true, h2FileKey, dbUser, dbPass);
            return;
        }

        Files.copy(mvDb, backup, StandardCopyOption.REPLACE_EXISTING);
        char[] encryptPass = Arrays.copyOf(h2FileKey, h2FileKey.length);
        try {
            log.info("[Vault] 开始原地加密 H2 数据库: {} ...", mvDb.getFileName());
            ChangeFileEncryption.execute(normalizedDir.toString(), dbName, "AES", null, encryptPass, true);
            verifyConnection(normalizedDir, dbName, true, h2FileKey, dbUser, dbPass);
            VaultFileStore.secureDelete(backup);
            VaultFileStore.secureDelete(traceDb);
            VaultFileStore.hardenPermissions(normalizedDir);
            log.info("[Vault] H2 数据库原地 AES 加密迁移完成且校验通过");
        } catch (Exception e) {
            log.error("[Vault] H2 数据库加密迁移失败，正在自动回滚至备份: {}", e.getMessage(), e);
            restoreBackupQuietly(backup, mvDb);
            throw e;
        } finally {
            VaultCrypto.wipe(encryptPass);
        }
    }

    /**
     * Decrypt an AES-encrypted H2 database back to plaintext in-place (when the user turns OFF the Vault switch).
     * Existing data and tables are preserved 100%.
     */
    public static void decryptDatabase(
            Path dataDir,
            String dbName,
            char[] h2FileKey,
            String dbUser,
            String dbPass) throws Exception {
        Path normalizedDir = dataDir.toAbsolutePath().normalize();
        Path mvDb = normalizedDir.resolve(dbName + ".mv.db");
        Path backup = normalizedDir.resolve(dbName + ".mv.db.vault-bak");

        if (!Files.isRegularFile(mvDb)) {
            log.info("[Vault] 未发现现有 H2 数据库文件 ({})，无需解密迁移", mvDb);
            return;
        }
        if (isPlaintextH2File(mvDb)) {
            log.info("[Vault] H2 数据库 ({}) 已是明文格式，跳过解密迁移", mvDb.getFileName());
            return;
        }

        Files.copy(mvDb, backup, StandardCopyOption.REPLACE_EXISTING);
        char[] decryptPass = Arrays.copyOf(h2FileKey, h2FileKey.length);
        try {
            log.info("[Vault] 开始原地解密 H2 数据库为普通明文格式: {} ...", mvDb.getFileName());
            ChangeFileEncryption.execute(normalizedDir.toString(), dbName, "AES", decryptPass, null, true);
            verifyConnection(normalizedDir, dbName, false, null, dbUser, dbPass);
            VaultFileStore.secureDelete(backup);
            log.info("[Vault] H2 数据库原地解密还原完成且校验通过");
        } catch (Exception e) {
            log.error("[Vault] H2 数据库解密还原失败，正在自动回滚至加密备份: {}", e.getMessage(), e);
            restoreBackupQuietly(backup, mvDb);
            throw e;
        } finally {
            VaultCrypto.wipe(decryptPass);
        }
    }

    public static void verifyConnection(
            Path dataDir,
            String dbName,
            boolean encrypted,
            char[] h2FileKey,
            String dbUser,
            String dbPass) throws Exception {
        StringBuilder url = new StringBuilder();
        url.append("jdbc:h2:file:")
                .append(dataDir.resolve(dbName).toAbsolutePath().normalize())
                .append(";IFEXISTS=TRUE;TRACE_LEVEL_FILE=0");
        String effectivePass;
        if (encrypted) {
            url.append(";CIPHER=AES");
            effectivePass = new String(h2FileKey) + " " + (dbPass != null ? dbPass : "");
        } else {
            effectivePass = dbPass != null ? dbPass : "";
        }
        Class.forName("org.h2.Driver");
        try (Connection conn = DriverManager.getConnection(url.toString(), dbUser, effectivePass);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1")) {
            if (!rs.next() || rs.getInt(1) != 1) {
                throw new IllegalStateException("H2 数据库自检查询返回异常结果");
            }
        }
    }

    /** Ensure H2 JDBC URL contains TRACE_LEVEL_FILE=0 and optionally CIPHER=AES without duplicating params. */
    public static String buildEffectiveH2Url(String originalUrl, boolean encrypted) {
        if (originalUrl == null || !originalUrl.startsWith("jdbc:h2:")) {
            return originalUrl;
        }
        String url = originalUrl;
        if (!url.toUpperCase().contains("TRACE_LEVEL_FILE=")) {
            url = url + ";TRACE_LEVEL_FILE=0";
        }
        if (encrypted && !url.toUpperCase().contains("CIPHER=")) {
            url = url + ";CIPHER=AES";
        }
        return url;
    }

    private static void restoreBackupQuietly(Path backup, Path target) {
        try {
            if (Files.isRegularFile(backup)) {
                Files.move(backup, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ex) {
            log.error("[Vault] 回滚 H2 数据库备份失败，请手动从 {} 恢复: {}", backup, ex.getMessage());
        }
    }
}
