package com.doubledimple.ociserver.service.nginx.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * nginx auth_basic_user_file 支持的 {SSHA}：base64(sha1(password + salt) + salt)
 */
public final class SshaPassword {

    private static final SecureRandom RANDOM = new SecureRandom();

    private SshaPassword() {
    }

    public static String hash(String password) {
        byte[] salt = new byte[8];
        RANDOM.nextBytes(salt);
        return hash(password, salt);
    }

    static String hash(String password, byte[] salt) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(password.getBytes(StandardCharsets.UTF_8));
            sha1.update(salt);
            byte[] digest = sha1.digest();
            byte[] out = new byte[digest.length + salt.length];
            System.arraycopy(digest, 0, out, 0, digest.length);
            System.arraycopy(salt, 0, out, digest.length, salt.length);
            return "{SSHA}" + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("密码哈希失败", e);
        }
    }

    public static boolean matches(String password, String stored) {
        if (password == null || stored == null || !stored.startsWith("{SSHA}")) {
            return false;
        }
        byte[] raw = Base64.getDecoder().decode(stored.substring(6));
        if (raw.length <= 20) {
            return false;
        }
        byte[] salt = new byte[raw.length - 20];
        System.arraycopy(raw, 20, salt, 0, salt.length);
        return MessageDigest.isEqual(hash(password, salt).getBytes(StandardCharsets.UTF_8),
                stored.getBytes(StandardCharsets.UTF_8));
    }
}
