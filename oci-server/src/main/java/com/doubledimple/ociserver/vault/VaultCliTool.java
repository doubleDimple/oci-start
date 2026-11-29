package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultFileStore;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import com.doubledimple.ocicommon.vault.VaultMeta;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Offline CLI inspection utility for encrypted vault files.
 *
 * <p>Even when logged into Linux as {@code root}, viewing any vault-encrypted file requires
 * interactively supplying the Master Password or Recovery Key:</p>
 * <pre>
 *   java -jar oci-server.jar --vault-status
 *   java -jar oci-server.jar --vault-cat ./data/upload/xxx_key.pem
 *   java -jar oci-server.jar --vault-decrypt ./data/upload/xxx_key.pem /tmp/out.pem
 * </pre>
 */
public final class VaultCliTool {

    private VaultCliTool() {
    }

    /**
     * Checks if args invoke a Vault CLI command. If handled, returns the process exit code (&gt;= 0);
     * otherwise returns {@code -1} so normal server startup proceeds.
     */
    public static int maybeHandle(String[] args) {
        if (args == null || args.length == 0) {
            return -1;
        }
        String cmd = null;
        String arg1 = null;
        String arg2 = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--vault-status".equals(a) || "--vault-cat".equals(a) || "--vault-decrypt".equals(a)) {
                cmd = a;
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    arg1 = args[i + 1];
                }
                if (i + 2 < args.length && !args[i + 2].startsWith("--")) {
                    arg2 = args[i + 2];
                }
                break;
            }
        }
        if (cmd == null) {
            return -1;
        }

        VaultBootstrapConfig cfg = VaultBootstrapConfig.resolve(args);
        VaultKeyHolder.configureDataDir(cfg.getDataDir());
        VaultMeta meta = VaultKeyHolder.reloadMeta();

        try {
            if ("--vault-status".equals(cmd)) {
                VaultFileStore.ScanReport report = VaultFileStore.scanDirectory(cfg.getUploadDir());
                boolean h2Plain = VaultH2Migrator.isPlaintextH2File(cfg.getDataDir().resolve(cfg.getDbName() + ".mv.db"));
                System.out.println("OCI-START Data Vault Status");
                System.out.println("  Data Directory   : " + cfg.getDataDir());
                System.out.println("  Upload Directory : " + cfg.getUploadDir());
                System.out.println("  Vault Enabled    : " + meta.isEnabled());
                System.out.println("  H2 DB Encrypted  : " + (meta.isEnabled() && meta.isH2Encrypted() && !h2Plain));
                System.out.println("  Encrypted Files  : " + report.getEncryptedCount());
                System.out.println("  Plaintext Files  : " + report.getPlaintextCount());
                return 0;
            }

            if (arg1 == null || arg1.trim().isEmpty()) {
                System.err.println("用法: --vault-cat <文件路径>  或  --vault-decrypt <密文路径> <输出路径>");
                return 2;
            }

            Path target = Paths.get(arg1).toAbsolutePath().normalize();
            if (!Files.isRegularFile(target)) {
                System.err.println("错误: 文件不存在 -> " + target);
                return 1;
            }

            if (VaultFileStore.isEncryptedFile(target)) {
                if (!meta.isEnabled()) {
                    System.err.println("错误: 文件是保险库密文，但未找到有效的元数据文件 " + VaultMeta.resolveMetaPath(cfg.getDataDir()));
                    return 1;
                }
                char[] secret = promptSecret("请输入数据保险库主密钥或恢复密钥: ");
                try {
                    if (!VaultKeyHolder.unlockWithSecret(secret, false)) {
                        System.err.println("错误: 主密钥或恢复密钥不正确，拒绝访问。");
                        return 1;
                    }
                } finally {
                    VaultCrypto.wipe(secret);
                }
            }

            byte[] plain = VaultFileStore.readDecryptedBytes(target);
            try {
                if ("--vault-cat".equals(cmd)) {
                    System.out.write(plain);
                    System.out.flush();
                } else {
                    if (arg2 == null || arg2.trim().isEmpty()) {
                        System.err.println("用法: --vault-decrypt <密文路径> <输出路径>");
                        return 2;
                    }
                    Path out = Paths.get(arg2).toAbsolutePath().normalize();
                    if (out.getParent() != null) {
                        Files.createDirectories(out.getParent());
                    }
                    Files.write(out, plain);
                    System.out.println("解密完成，已输出至: " + out);
                }
                return 0;
            } finally {
                VaultCrypto.wipe(plain);
                VaultKeyHolder.seal();
            }
        } catch (Exception e) {
            System.err.println("操作失败: " + e.getMessage());
            VaultKeyHolder.seal();
            return 1;
        }
    }

    private static char[] promptSecret(String prompt) throws IOException {
        Console console = System.console();
        if (console != null) {
            char[] pwd = console.readPassword("%s", prompt);
            return pwd != null ? pwd : new char[0];
        }
        System.err.print(prompt);
        System.err.flush();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line = reader.readLine();
        return line != null ? line.toCharArray() : new char[0];
    }
}
