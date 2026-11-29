package com.doubledimple.ocicommon.vault;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Set;

/**
 * Public metadata persisted to {@code ./data/.vault-meta.json}.
 *
 * <p>NEVER stores the master password, recovery key, or plaintext DEK — only random salts,
 * KDF parameters, and AES-256-GCM wrapped DEK blobs.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class VaultMeta {

    public static final String META_FILE_NAME = ".vault-meta.json";
    public static final int CURRENT_VERSION = 1;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private int version = CURRENT_VERSION;
    private boolean enabled;
    private boolean h2Encrypted;
    private String kdfAlgorithm = VaultCrypto.KDF_ALGORITHM;
    private int kdfIterations = VaultCrypto.DEFAULT_KDF_ITERATIONS;
    private String passwordSalt;
    private String recoverySalt;
    private String wrappedDekByPassword;
    private String wrappedDekByRecovery;
    private String createdAt;
    private String updatedAt;

    public static Path resolveMetaPath(Path dataDir) {
        Path base = (dataDir != null ? dataDir : Paths.get("./data")).toAbsolutePath().normalize();
        return base.resolve(META_FILE_NAME);
    }

    public static VaultMeta loadOrDisabled(Path dataDir) {
        Path path = resolveMetaPath(dataDir);
        if (!Files.isRegularFile(path)) {
            return disabledMeta();
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length == 0) {
                return disabledMeta();
            }
            VaultMeta meta = MAPPER.readValue(bytes, VaultMeta.class);
            return meta != null ? meta : disabledMeta();
        } catch (Exception e) {
            throw new IllegalStateException("无法读取数据保险库元数据文件: " + path + " (" + e.getMessage() + ")", e);
        }
    }

    public static VaultMeta disabledMeta() {
        VaultMeta meta = new VaultMeta();
        meta.setVersion(CURRENT_VERSION);
        meta.setEnabled(false);
        meta.setH2Encrypted(false);
        meta.setUpdatedAt(Instant.now().toString());
        return meta;
    }

    public static void save(Path dataDir, VaultMeta meta) throws IOException {
        Path path = resolveMetaPath(dataDir);
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            setDirPermissions700(parent);
        }
        String now = Instant.now().toString();
        if (meta.getCreatedAt() == null || meta.getCreatedAt().isEmpty()) {
            meta.setCreatedAt(now);
        }
        meta.setUpdatedAt(now);

        byte[] json = MAPPER.writeValueAsString(meta).getBytes(StandardCharsets.UTF_8);
        Path tmp = parent.resolve(META_FILE_NAME + ".tmp");
        Files.write(tmp, json);
        setFilePermissions600(tmp);
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
        setFilePermissions600(path);
    }

    public static void deleteIfExists(Path dataDir) {
        try {
            Files.deleteIfExists(resolveMetaPath(dataDir));
        } catch (IOException ignored) {
        }
    }

    public byte[] decodePasswordSalt() {
        return passwordSalt == null ? null : Base64.getDecoder().decode(passwordSalt);
    }

    public byte[] decodeRecoverySalt() {
        return recoverySalt == null ? null : Base64.getDecoder().decode(recoverySalt);
    }

    static void setFilePermissions600(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (Exception ignored) {
            file.toFile().setReadable(false, false);
            file.toFile().setWritable(false, false);
            file.toFile().setReadable(true, true);
            file.toFile().setWritable(true, true);
        }
    }

    static void setDirPermissions700(Path dir) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
            );
            Files.setPosixFilePermissions(dir, perms);
        } catch (Exception ignored) {
            // Non-POSIX filesystem
        }
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isH2Encrypted() {
        return h2Encrypted;
    }

    public void setH2Encrypted(boolean h2Encrypted) {
        this.h2Encrypted = h2Encrypted;
    }

    public String getKdfAlgorithm() {
        return kdfAlgorithm;
    }

    public void setKdfAlgorithm(String kdfAlgorithm) {
        this.kdfAlgorithm = kdfAlgorithm;
    }

    public int getKdfIterations() {
        return kdfIterations;
    }

    public void setKdfIterations(int kdfIterations) {
        this.kdfIterations = kdfIterations;
    }

    public String getPasswordSalt() {
        return passwordSalt;
    }

    public void setPasswordSalt(String passwordSalt) {
        this.passwordSalt = passwordSalt;
    }

    public String getRecoverySalt() {
        return recoverySalt;
    }

    public void setRecoverySalt(String recoverySalt) {
        this.recoverySalt = recoverySalt;
    }

    public String getWrappedDekByPassword() {
        return wrappedDekByPassword;
    }

    public void setWrappedDekByPassword(String wrappedDekByPassword) {
        this.wrappedDekByPassword = wrappedDekByPassword;
    }

    public String getWrappedDekByRecovery() {
        return wrappedDekByRecovery;
    }

    public void setWrappedDekByRecovery(String wrappedDekByRecovery) {
        this.wrappedDekByRecovery = wrappedDekByRecovery;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }
}
