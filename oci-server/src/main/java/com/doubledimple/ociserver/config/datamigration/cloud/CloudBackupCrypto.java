package com.doubledimple.ociserver.config.datamigration.cloud;

import com.doubledimple.ociserver.config.datamigration.DatabaseExportService;
import com.doubledimple.ociserver.config.datamigration.DatabaseImportService;
import com.doubledimple.ociserver.config.datamigration.MigrationImportException;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.GZIPInputStream;

import static com.doubledimple.ocicommon.utils.ZipUtils.gzip;

/**
 * Passphrase-based authenticated encryption (PBKDF2-HMAC-SHA256 + AES-256-GCM) for cloud backups.
 * Plaintext is gzipped UTF-8 V2 migration SQL bounded to 50 MiB; envelope is bounded to 10 MiB.
 */
public final class CloudBackupCrypto {
    public static final String BEGIN = "-----BEGIN OCI-START CLOUD BACKUP-----";
    public static final String END = "-----END OCI-START CLOUD BACKUP-----";
    private static final String KDF_PREFIX = "KDF:PBKDF2-HMAC-SHA256:";
    private static final int DEFAULT_ITERATIONS = 210_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 1_000_000;
    private static final int SALT_BYTES = 16;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_PASSPHRASE_LENGTH = 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    private CloudBackupCrypto() {}

    public static boolean isCloudEnvelope(String content) {
        if (content == null) return false;
        String trimmed = stripBom(content).trim();
        return trimmed.startsWith(BEGIN);
    }

    public static byte[] encryptSql(String sql, String passphrase) throws Exception {
        validatePassphrase(passphrase);
        byte[] compressed = gzip(sql);
        if (compressed.length > DatabaseExportService.MAX_ENVELOPE_BYTES * 3 / 4 - 1024) {
            throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "加密备份超过 10 MiB 限制");
        }
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(iv);
        byte[] key = deriveKey(passphrase, salt, DEFAULT_ITERATIONS);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(compressed);
            StringBuilder envelope = new StringBuilder();
            envelope.append(BEGIN).append('\n');
            envelope.append("VERSION:1\n");
            envelope.append(KDF_PREFIX).append(DEFAULT_ITERATIONS).append('\n');
            envelope.append("SALT:").append(Base64.getEncoder().encodeToString(salt)).append('\n');
            envelope.append("IV:").append(Base64.getEncoder().encodeToString(iv)).append('\n');
            envelope.append("DATA:").append(Base64.getEncoder().encodeToString(cipherBytes)).append('\n');
            envelope.append(END).append('\n');
            byte[] bytes = envelope.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > DatabaseExportService.MAX_ENVELOPE_BYTES) {
                throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "加密备份超过 10 MiB 限制");
            }
            return bytes;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public static String decryptSql(String rawEnvelope, String passphrase) {
        if (rawEnvelope == null) throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:nullContent");
        if (rawEnvelope.getBytes(StandardCharsets.UTF_8).length > DatabaseImportService.MAX_UPLOAD_BYTES) {
            throw new MigrationImportException("migration.limitExceeded", "rejected", "cloud:envelopeTooLarge");
        }
        String trimmed = stripBom(rawEnvelope).trim();
        String[] lines = trimmed.split("\\r?\\n", -1);
        if (lines.length != 7
                || !BEGIN.equals(lines[0])
                || !"VERSION:1".equals(lines[1])
                || !lines[2].startsWith(KDF_PREFIX)
                || !lines[3].startsWith("SALT:")
                || !lines[4].startsWith("IV:")
                || !lines[5].startsWith("DATA:")
                || !END.equals(lines[6])) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:invalidEnvelope");
        }
        if (passphrase == null || passphrase.trim().isEmpty()) {
            throw new MigrationImportException("migration.invalidKey", "rejected", "cloud:missingPassphrase");
        }
        final int iterations;
        try {
            iterations = Integer.parseInt(lines[2].substring(KDF_PREFIX.length()).trim());
        } catch (NumberFormatException e) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:invalidIterations");
        }
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:iterationsOutOfRange");
        }
        final byte[] salt;
        final byte[] iv;
        final byte[] cipherBytes;
        try {
            salt = Base64.getDecoder().decode(lines[3].substring(5).trim());
            iv = Base64.getDecoder().decode(lines[4].substring(3).trim());
            cipherBytes = Base64.getDecoder().decode(lines[5].substring(5).trim());
        } catch (IllegalArgumentException e) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:invalidBase64");
        }
        if (salt.length != SALT_BYTES || iv.length != IV_BYTES || cipherBytes.length <= TAG_BITS / 8) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:invalidCryptoParams");
        }

        byte[] key;
        try {
            key = deriveKey(passphrase.trim(), salt, iterations);
        } catch (Exception e) {
            throw new MigrationImportException("migration.invalidKey", "rejected", "cloud:kdfFailed");
        }
        byte[] compressed;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            compressed = cipher.doFinal(cipherBytes);
        } catch (Exception e) {
            throw new MigrationImportException("migration.invalidKey", "rejected", "cloud:gcmAuthFailed");
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        try (GZIPInputStream gzipIn = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = gzipIn.read(buffer)) != -1) {
                if ((long) out.size() + count > DatabaseImportService.MAX_SQL_BYTES) {
                    throw new MigrationImportException("migration.limitExceeded", "rejected", "cloud:sqlTooLarge");
                }
                out.write(buffer, 0, count);
            }
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
        } catch (MigrationImportException e) {
            throw e;
        } catch (Exception e) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:gunzipOrUtf8Failed");
        }
    }

    public static void validatePassphrase(String passphrase) {
        if (passphrase == null || passphrase.trim().length() < MIN_PASSPHRASE_LENGTH) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidPassphrase",
                    "备份加密口令至少需要 " + MIN_PASSPHRASE_LENGTH + " 位字符");
        }
        if (passphrase.length() > 256) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidPassphrase", "备份加密口令长度不能超过 256 位");
        }
    }

    private static byte[] deriveKey(String passphrase, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return factory.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String stripBom(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }
}
