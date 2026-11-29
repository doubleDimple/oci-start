package com.doubledimple.ocicommon.vault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.UUID;

/**
 * Transparent encrypted file store for runtime data files (PEM keys, GCP credentials, certs, console keys).
 *
 * <ul>
 *   <li>When Data Vault is enabled &amp; unlocked: writes AES-256-GCM ciphertext with {@code OCIV1\0} header and {@code 0600} permissions.</li>
 *   <li>When reading: auto-detects {@code OCIV1\0} magic header — decrypts ciphertext strictly in memory and stays 100% backward compatible with legacy plaintext files.</li>
 *   <li>For external CLI tools ({@code ssh -i}, {@code oci}) that require a filesystem path: materializes a {@code 0600} ephemeral copy into Linux {@code /dev/shm} RAM tmpfs and securely wipes it on close.</li>
 * </ul>
 */
public final class VaultFileStore {

    private static final Logger log = LoggerFactory.getLogger(VaultFileStore.class);

    private VaultFileStore() {
    }

    public static final class ScanReport {
        private final int encryptedCount;
        private final int plaintextCount;
        private final int skippedCount;

        public ScanReport(int encryptedCount, int plaintextCount, int skippedCount) {
            this.encryptedCount = encryptedCount;
            this.plaintextCount = plaintextCount;
            this.skippedCount = skippedCount;
        }

        public int getEncryptedCount() {
            return encryptedCount;
        }

        public int getPlaintextCount() {
            return plaintextCount;
        }

        public int getSkippedCount() {
            return skippedCount;
        }
    }

    public static final class MigrationReport {
        private final int convertedCount;
        private final int alreadyTargetCount;
        private final int skippedCount;

        public MigrationReport(int convertedCount, int alreadyTargetCount, int skippedCount) {
            this.convertedCount = convertedCount;
            this.alreadyTargetCount = alreadyTargetCount;
            this.skippedCount = skippedCount;
        }

        public int getConvertedCount() {
            return convertedCount;
        }

        public int getAlreadyTargetCount() {
            return alreadyTargetCount;
        }

        public int getSkippedCount() {
            return skippedCount;
        }
    }

    /** AutoCloseable handle for an ephemeral plaintext key materialized for an external CLI process. */
    public static final class TempKeyHandle implements AutoCloseable {
        private final Path path;
        private final boolean temporary;

        public TempKeyHandle(Path path, boolean temporary) {
            this.path = path;
            this.temporary = temporary;
        }

        public Path getPath() {
            return path;
        }

        public boolean isTemporary() {
            return temporary;
        }

        @Override
        public void close() {
            if (temporary && path != null) {
                secureDelete(path);
            }
        }
    }

    /** Check whether a file on disk is encrypted by the vault. */
    public static boolean isEncryptedFile(Path path) {
        if (path == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            long size = Files.size(path);
            if (size < VaultCrypto.FILE_MAGIC.length + VaultCrypto.GCM_IV_BYTES + 16) {
                return false;
            }
            byte[] header = new byte[VaultCrypto.FILE_MAGIC.length];
            try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ)) {
                int read = in.read(header);
                if (read < header.length) {
                    return false;
                }
            }
            for (int i = 0; i < header.length; i++) {
                if (header[i] != VaultCrypto.FILE_MAGIC[i]) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Write plaintext bytes atomically; encrypts automatically if Vault is enabled &amp; unlocked. */
    public static void writeBytes(Path target, byte[] plaintext) throws IOException {
        if (target == null) {
            throw new IllegalArgumentException("target path must not be null");
        }
        byte[] dataToWrite = plaintext != null ? plaintext : new byte[0];
        if (VaultKeyHolder.isEnabled()) {
            byte[] fileKey = VaultKeyHolder.copyFileKey();
            if (fileKey == null) {
                throw new IOException("数据保险库尚未解锁，拒绝写入未加密文件: " + target.getFileName());
            }
            try {
                dataToWrite = VaultCrypto.encryptFileBytes(dataToWrite, fileKey);
            } catch (GeneralSecurityException e) {
                throw new IOException("文件加密失败: " + e.getMessage(), e);
            } finally {
                VaultCrypto.wipe(fileKey);
            }
        }
        writeRawAtomically(target, dataToWrite);
    }

    public static void writeString(Path target, String content) throws IOException {
        writeBytes(target, (content != null ? content : "").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Read raw file and return plaintext bytes in memory.
     * Transparently decrypts vault files and seamlessly reads legacy plaintext files.
     */
    public static byte[] readDecryptedBytes(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            throw new FileNotFoundException("文件不存在: " + path);
        }
        byte[] raw = Files.readAllBytes(path);
        if (!VaultCrypto.hasMagicHeader(raw)) {
            return raw;
        }
        byte[] fileKey = VaultKeyHolder.copyFileKey();
        if (fileKey == null) {
            throw new IOException("文件已由数据保险库加密，请先解锁保险库后再访问: " + path.getFileName());
        }
        try {
            return VaultCrypto.decryptFileBytes(raw, fileKey);
        } catch (GeneralSecurityException e) {
            throw new IOException("保险库文件解密失败（密钥不匹配或文件已损坏）: " + path.getFileName(), e);
        } finally {
            VaultCrypto.wipe(fileKey);
        }
    }

    public static String readDecryptedString(Path path) throws IOException {
        return new String(readDecryptedBytes(path), StandardCharsets.UTF_8);
    }

    /** Open an in-memory InputStream of the decrypted file contents (never touches disk). */
    public static InputStream openDecryptedStream(Path path) throws IOException {
        return new ByteArrayInputStream(readDecryptedBytes(path));
    }

    public static InputStream openDecryptedStream(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            throw new FileNotFoundException("文件路径为空");
        }
        return openDecryptedStream(Paths.get(path));
    }

    /**
     * Materialize a temporary plaintext copy for external native binaries (such as {@code ssh -i} or {@code oci} CLI).
     * Prefers Linux RAM tmpfs {@code /dev/shm} so decrypted key material never touches physical disk.
     * If the source file is not encrypted, returns the original path directly without creating a temp file.
     */
    public static TempKeyHandle materializeForExternalProcess(Path sourcePath, String prefix) throws IOException {
        if (sourcePath == null || !Files.isRegularFile(sourcePath)) {
            throw new FileNotFoundException("密钥文件不存在: " + sourcePath);
        }
        if (!isEncryptedFile(sourcePath)) {
            return new TempKeyHandle(sourcePath.toAbsolutePath().normalize(), false);
        }
        byte[] plaintext = readDecryptedBytes(sourcePath);
        try {
            Path tempDir = resolveEphemeralRamDir();
            String safePrefix = (prefix != null && !prefix.trim().isEmpty()) ? prefix : "vault-key";
            Path tempFile = tempDir.resolve(safePrefix + "-" + UUID.randomUUID() + ".tmp");
            writeRawAtomically(tempFile, plaintext);
            return new TempKeyHandle(tempFile, true);
        } finally {
            VaultCrypto.wipe(plaintext);
        }
    }

    /**
     * Write ephemeral plaintext directly to Linux RAM tmpfs {@code /dev/shm} (or fallback temp dir)
     * with {@code 0600} permissions; caller MUST close the returned handle to securely wipe it.
     */
    public static TempKeyHandle createEphemeralPlaintextFile(byte[] plaintext, String prefix, String suffix)
            throws IOException {
        Path tempDir = resolveEphemeralRamDir();
        String safePrefix = (prefix != null && !prefix.trim().isEmpty()) ? prefix : "vault-tmp";
        String safeSuffix = (suffix != null && !suffix.trim().isEmpty()) ? suffix : ".tmp";
        Path tempFile = tempDir.resolve(safePrefix + "-" + UUID.randomUUID() + safeSuffix);
        writeRawAtomically(tempFile, plaintext != null ? plaintext : new byte[0]);
        return new TempKeyHandle(tempFile, true);
    }

    /** Scan upload directory and count encrypted vs plaintext managed files. */
    public static ScanReport scanDirectory(Path rootDir) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return new ScanReport(0, 0, 0);
        }
        final int[] encrypted = new int[]{0};
        final int[] plaintext = new int[]{0};
        final int[] skipped = new int[]{0};
        try {
            Files.walkFileTree(rootDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || shouldSkipManagedFile(rootDir, file)) {
                        skipped[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                    if (isEncryptedFile(file)) {
                        encrypted[0]++;
                    } else {
                        plaintext[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("扫描保险库目录失败: {}", e.getMessage());
        }
        return new ScanReport(encrypted[0], plaintext[0], skipped[0]);
    }

    /**
     * Bulk migrate all managed files under {@code rootDir} either plaintext -> encrypted or encrypted -> plaintext.
     * Each file is verified before atomic replacement to guarantee zero data loss.
     */
    public static MigrationReport migrateDirectory(Path rootDir, final boolean encrypt, final byte[] fileKey)
            throws IOException {
        if (rootDir == null || !Files.exists(rootDir)) {
            return new MigrationReport(0, 0, 0);
        }
        if (fileKey == null || fileKey.length != VaultCrypto.KEY_BYTES) {
            throw new IllegalStateException("文件加密密钥不可用");
        }
        final int[] converted = new int[]{0};
        final int[] already = new int[]{0};
        final int[] skipped = new int[]{0};

        Files.walkFileTree(rootDir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                VaultMeta.setDirPermissions700(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || shouldSkipManagedFile(rootDir, file)) {
                    skipped[0]++;
                    return FileVisitResult.CONTINUE;
                }
                byte[] raw = Files.readAllBytes(file);
                boolean isEnc = VaultCrypto.hasMagicHeader(raw);
                try {
                    if (encrypt) {
                        if (isEnc) {
                            VaultMeta.setFilePermissions600(file);
                            already[0]++;
                            return FileVisitResult.CONTINUE;
                        }
                        byte[] cipher = VaultCrypto.encryptFileBytes(raw, fileKey);
                        // Round-trip sanity check before overwriting
                        byte[] check = VaultCrypto.decryptFileBytes(cipher, fileKey);
                        if (!Arrays.equals(raw, check)) {
                            throw new IOException("加密自校验失败: " + file.getFileName());
                        }
                        VaultCrypto.wipe(check);
                        writeRawAtomically(file, cipher);
                        converted[0]++;
                    } else {
                        if (!isEnc) {
                            already[0]++;
                            return FileVisitResult.CONTINUE;
                        }
                        byte[] plain = VaultCrypto.decryptFileBytes(raw, fileKey);
                        writeRawAtomically(file, plain);
                        VaultCrypto.wipe(plain);
                        converted[0]++;
                    }
                } catch (GeneralSecurityException e) {
                    throw new IOException("文件加解密迁移失败 (" + file.getFileName() + "): " + e.getMessage(), e);
                } finally {
                    VaultCrypto.wipe(raw);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new MigrationReport(converted[0], already[0], skipped[0]);
    }

    /** Harden POSIX permissions (0700 dirs, 0600 files) across a data directory tree. */
    public static void hardenPermissions(Path rootDir) {
        if (rootDir == null || !Files.exists(rootDir)) {
            return;
        }
        try {
            Files.walkFileTree(rootDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    VaultMeta.setDirPermissions700(dir);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        VaultMeta.setFilePermissions600(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log.debug("收紧数据目录权限跳过: {}", e.getMessage());
        }
    }

    /** Overwrite file contents with random bytes before deleting to minimize disk forensics remnants. */
    public static void secureDelete(Path path) {
        if (path == null) {
            return;
        }
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                long size = Files.size(path);
                if (size > 0 && size <= 64L * 1024L * 1024L) {
                    byte[] noise = VaultCrypto.randomBytes((int) Math.min(size, 65536));
                    try (java.io.OutputStream out = Files.newOutputStream(path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                        long remaining = size;
                        while (remaining > 0) {
                            int chunk = (int) Math.min(remaining, noise.length);
                            out.write(noise, 0, chunk);
                            remaining -= chunk;
                        }
                        out.flush();
                    } finally {
                        VaultCrypto.wipe(noise);
                    }
                }
            }
            Files.deleteIfExists(path);
        } catch (Exception e) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
    }

    /** Check whether a path should be excluded from upload-dir bulk encryption (locks, macOS metadata, temp). */
    public static boolean shouldSkipManagedFile(Path rootDir, Path file) {
        String name = file.getFileName() != null ? file.getFileName().toString() : "";
        if (name.isEmpty()
                || ".DS_Store".equals(name)
                || VaultMeta.META_FILE_NAME.equals(name)
                || name.endsWith(".lock")
                || name.endsWith(".tmp")
                || name.endsWith(".vault-bak")
                || name.startsWith("known_hosts-")) {
            return true;
        }
        // Never touch external Nginx live runtime directory if baseDir happens to be ./data
        if (rootDir != null) {
            Path rel = rootDir.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize());
            if (rel.getNameCount() > 0 && "nginx".equalsIgnoreCase(rel.getName(0).toString())) {
                return true;
            }
        }
        return false;
    }

    private static Path resolveEphemeralRamDir() throws IOException {
        Path devShm = Paths.get("/dev/shm");
        Path base;
        if (Files.isDirectory(devShm) && Files.isWritable(devShm)) {
            base = devShm.resolve("oci-start-vault");
        } else {
            base = Paths.get(System.getProperty("java.io.tmpdir"), "oci-start-vault");
        }
        Files.createDirectories(base);
        VaultMeta.setDirPermissions700(base);
        return base;
    }

    private static void writeRawAtomically(Path target, byte[] bytes) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            VaultMeta.setDirPermissions700(parent);
        }
        Path tmp = parent.resolve("." + normalized.getFileName() + "." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            VaultMeta.setFilePermissions600(tmp);
            try {
                Files.move(tmp, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
            VaultMeta.setFilePermissions600(normalized);
        } catch (IOException e) {
            secureDelete(tmp);
            throw e;
        }
    }

    /** Helper for File-based callers. */
    public static boolean existsAndReadable(String path) {
        if (path == null || path.trim().isEmpty()) {
            return false;
        }
        File f = new File(path);
        return f.isFile() && f.canRead();
    }
}
