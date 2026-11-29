package com.doubledimple.ocicommon.vault;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * Core cryptographic primitives for the Data Vault (Envelope Encryption).
 *
 * <ul>
 *   <li>KDF: PBKDF2WithHmacSHA256 (310,000 iterations, 256-bit random salt)</li>
 *   <li>AEAD: AES-256-GCM (96-bit random IV, 128-bit authentication tag)</li>
 *   <li>Subkey derivation: HMAC-SHA256 domain-separated file key &amp; H2 cipher key</li>
 * </ul>
 *
 * <p>Master passwords and DEKs never touch disk and are wiped from temporary buffers
 * immediately after derivation.</p>
 */
public final class VaultCrypto {

    public static final String KDF_ALGORITHM = "PBKDF2WithHmacSHA256";
    public static final int DEFAULT_KDF_ITERATIONS = 310_000;
    public static final int SALT_BYTES = 32;
    public static final int KEY_BYTES = 32; // 256-bit
    public static final int GCM_IV_BYTES = 12;
    public static final int GCM_TAG_BITS = 128;

    /** 6-byte magic header for encrypted vault files on disk: "OCIV1\0" */
    public static final byte[] FILE_MAGIC = new byte[]{'O', 'C', 'I', 'V', '1', 0x00};

    private static final String AES_GCM = "AES/GCM/NoPadding";
    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final byte[] FILE_KEY_DOMAIN = "oci-start-vault-file-key-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] H2_KEY_DOMAIN = "oci-start-vault-h2-cipher-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] WRAP_AAD_PASSWORD = "oci-start-vault-wrap-password-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] WRAP_AAD_RECOVERY = "oci-start-vault-wrap-recovery-v1".getBytes(StandardCharsets.UTF_8);

    // Crockford-like unambiguous uppercase alphabet (no 0/O, 1/I/L)
    private static final char[] RECOVERY_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ".toCharArray();
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private VaultCrypto() {
    }

    public static byte[] randomBytes(int length) {
        byte[] buf = new byte[length];
        SECURE_RANDOM.nextBytes(buf);
        return buf;
    }

    /** Generate a 256-bit random Data Encryption Key (DEK). */
    public static byte[] generateDek() {
        return randomBytes(KEY_BYTES);
    }

    /**
     * Generate a high-entropy human-readable recovery key (~150 bits of entropy):
     * {@code OCIV-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX} (30 symbols from 31-char alphabet).
     */
    public static String generateRecoveryKey() {
        StringBuilder sb = new StringBuilder(42);
        sb.append("OCIV");
        for (int group = 0; group < 6; group++) {
            sb.append('-');
            for (int i = 0; i < 5; i++) {
                sb.append(RECOVERY_ALPHABET[SECURE_RANDOM.nextInt(RECOVERY_ALPHABET.length)]);
            }
        }
        return sb.toString();
    }

    /** Normalize user-entered recovery key (trim, uppercase, strip whitespace). */
    public static char[] normalizeRecoveryKey(char[] input) {
        if (input == null) {
            return new char[0];
        }
        StringBuilder sb = new StringBuilder(input.length);
        for (int i = 0; i < input.length; i++) {
            char c = input[i];
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toUpperCase(c));
            }
        }
        char[] out = new char[sb.length()];
        sb.getChars(0, sb.length(), out, 0);
        return out;
    }

    /** Validate master password strength (8-128 chars, at least 1 letter + 1 digit, no leading/trailing spaces). */
    public static void validateMasterPassword(String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("主密钥不能为空");
        }
        if (password.length() < 8) {
            throw new IllegalArgumentException("主密钥长度至少需要 8 位");
        }
        if (password.length() > 128) {
            throw new IllegalArgumentException("主密钥长度不能超过 128 位");
        }
        if (password.trim().length() != password.length()) {
            throw new IllegalArgumentException("主密钥首尾不能包含空格");
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (Character.isLetter(c)) hasLetter = true;
            else if (Character.isDigit(c)) hasDigit = true;
        }
        if (!hasLetter || !hasDigit) {
            throw new IllegalArgumentException("主密钥必须同时包含字母和数字");
        }
    }

    public static byte[] deriveKek(char[] secret, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(secret, salt, iterations, KEY_BYTES * 8);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance(KDF_ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    /** Wrap DEK using KEK derived from master password. Returns Base64(IV || Ciphertext+Tag). */
    public static String wrapDekWithPassword(byte[] dek, char[] password, byte[] salt, int iterations)
            throws GeneralSecurityException {
        return wrapDek(dek, password, salt, iterations, WRAP_AAD_PASSWORD);
    }

    /** Wrap DEK using KEK derived from recovery key. Returns Base64(IV || Ciphertext+Tag). */
    public static String wrapDekWithRecovery(byte[] dek, char[] recoveryKey, byte[] salt, int iterations)
            throws GeneralSecurityException {
        char[] normalized = normalizeRecoveryKey(recoveryKey);
        try {
            return wrapDek(dek, normalized, salt, iterations, WRAP_AAD_RECOVERY);
        } finally {
            wipe(normalized);
        }
    }

    /** Attempt to unwrap DEK with master password. Returns null if password does not match. */
    public static byte[] unwrapDekWithPassword(String wrappedBase64, char[] password, byte[] salt, int iterations) {
        return unwrapDek(wrappedBase64, password, salt, iterations, WRAP_AAD_PASSWORD);
    }

    /** Attempt to unwrap DEK with recovery key. Returns null if recovery key does not match. */
    public static byte[] unwrapDekWithRecovery(String wrappedBase64, char[] recoveryKey, byte[] salt, int iterations) {
        char[] normalized = normalizeRecoveryKey(recoveryKey);
        try {
            return unwrapDek(wrappedBase64, normalized, salt, iterations, WRAP_AAD_RECOVERY);
        } finally {
            wipe(normalized);
        }
    }

    private static String wrapDek(byte[] dek, char[] secret, byte[] salt, int iterations, byte[] aad)
            throws GeneralSecurityException {
        byte[] kek = deriveKek(secret, salt, iterations);
        try {
            byte[] iv = randomBytes(GCM_IV_BYTES);
            Cipher cipher = Cipher.getInstance(AES_GCM);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            byte[] ciphertext = cipher.doFinal(dek);
            byte[] packed = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, packed, 0, iv.length);
            System.arraycopy(ciphertext, 0, packed, iv.length, ciphertext.length);
            return Base64.getEncoder().encodeToString(packed);
        } finally {
            wipe(kek);
        }
    }

    private static byte[] unwrapDek(String wrappedBase64, char[] secret, byte[] salt, int iterations, byte[] aad) {
        if (wrappedBase64 == null || wrappedBase64.trim().isEmpty() || secret == null || secret.length == 0) {
            return null;
        }
        byte[] kek = null;
        try {
            byte[] packed = Base64.getDecoder().decode(wrappedBase64.trim());
            if (packed.length <= GCM_IV_BYTES + 16) {
                return null;
            }
            byte[] iv = Arrays.copyOfRange(packed, 0, GCM_IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(packed, GCM_IV_BYTES, packed.length);
            kek = deriveKek(secret, salt, iterations);
            Cipher cipher = Cipher.getInstance(AES_GCM);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            byte[] dek = cipher.doFinal(ciphertext);
            if (dek.length != KEY_BYTES) {
                wipe(dek);
                return null;
            }
            return dek;
        } catch (Exception e) {
            return null;
        } finally {
            wipe(kek);
        }
    }

    /** Derive domain-separated 256-bit AES key for encrypting files under ./data/upload/. */
    public static byte[] deriveFileKey(byte[] dek) throws GeneralSecurityException {
        return hmacSha256(dek, FILE_KEY_DOMAIN);
    }

    /**
     * Derive domain-separated H2 file encryption password (64 lowercase hex chars, safe for H2 JDBC space-separated password).
     */
    public static char[] deriveH2FilePassword(byte[] dek) throws GeneralSecurityException {
        byte[] sub = hmacSha256(dek, H2_KEY_DOMAIN);
        try {
            char[] hex = new char[sub.length * 2];
            for (int i = 0; i < sub.length; i++) {
                int v = sub[i] & 0xFF;
                hex[i * 2] = HEX_CHARS[v >>> 4];
                hex[i * 2 + 1] = HEX_CHARS[v & 0x0F];
            }
            return hex;
        } finally {
            wipe(sub);
        }
    }

    /** Check whether raw bytes start with the vault file magic header "OCIV1\0". */
    public static boolean hasMagicHeader(byte[] data) {
        if (data == null || data.length < FILE_MAGIC.length + GCM_IV_BYTES + 16) {
            return false;
        }
        for (int i = 0; i < FILE_MAGIC.length; i++) {
            if (data[i] != FILE_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /** Encrypt plaintext bytes into envelope format: MAGIC(6B) || IV(12B) || AES-256-GCM(plaintext). */
    public static byte[] encryptFileBytes(byte[] plaintext, byte[] fileKey) throws GeneralSecurityException {
        byte[] iv = randomBytes(GCM_IV_BYTES);
        Cipher cipher = Cipher.getInstance(AES_GCM);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(fileKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(FILE_MAGIC);
        byte[] ciphertext = cipher.doFinal(plaintext);

        byte[] result = new byte[FILE_MAGIC.length + iv.length + ciphertext.length];
        System.arraycopy(FILE_MAGIC, 0, result, 0, FILE_MAGIC.length);
        System.arraycopy(iv, 0, result, FILE_MAGIC.length, iv.length);
        System.arraycopy(ciphertext, 0, result, FILE_MAGIC.length + iv.length, ciphertext.length);
        return result;
    }

    /** Decrypt envelope bytes produced by {@link #encryptFileBytes(byte[], byte[])}. */
    public static byte[] decryptFileBytes(byte[] envelope, byte[] fileKey) throws GeneralSecurityException {
        if (!hasMagicHeader(envelope)) {
            throw new GeneralSecurityException("文件不是有效的保险库密文格式");
        }
        int ivStart = FILE_MAGIC.length;
        int ctStart = ivStart + GCM_IV_BYTES;
        byte[] iv = Arrays.copyOfRange(envelope, ivStart, ctStart);
        byte[] ciphertext = Arrays.copyOfRange(envelope, ctStart, envelope.length);
        Cipher cipher = Cipher.getInstance(AES_GCM);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(fileKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(FILE_MAGIC);
        return cipher.doFinal(ciphertext);
    }

    private static byte[] hmacSha256(byte[] key, byte[] message) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        mac.init(new SecretKeySpec(key, HMAC_SHA256));
        return mac.doFinal(message);
    }

    public static void wipe(byte[] bytes) {
        if (bytes != null) {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public static void wipe(char[] chars) {
        if (chars != null) {
            Arrays.fill(chars, '\0');
        }
    }
}
