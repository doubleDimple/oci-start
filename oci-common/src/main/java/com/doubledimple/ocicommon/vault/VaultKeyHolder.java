package com.doubledimple.ocicommon.vault;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Process-scoped, RAM-only holder for the active Data Encryption Key (DEK) and vault state.
 *
 * <p>The unlocked DEK and derived keys live strictly in JVM heap memory ({@code byte[]}/{@code char[]}),
 * are NEVER written to disk, NEVER logged, and are zero-wiped on {@link #seal()} or JVM shutdown.</p>
 */
public final class VaultKeyHolder {

    public enum TransitionAction {
        NONE,
        ENABLE_ENCRYPT_DB,
        DISABLE_DECRYPT_DB,
        SEAL_NOW
    }

    public static final class TransitionRequest {
        private final TransitionAction action;
        private final char[] h2FileKey;
        private final VaultMeta targetMeta;
        private final Path uploadDir;

        public TransitionRequest(TransitionAction action, char[] h2FileKey, VaultMeta targetMeta, Path uploadDir) {
            this.action = action;
            this.h2FileKey = h2FileKey != null ? Arrays.copyOf(h2FileKey, h2FileKey.length) : null;
            this.targetMeta = targetMeta;
            this.uploadDir = uploadDir;
        }

        public TransitionAction getAction() {
            return action;
        }

        public char[] copyH2FileKey() {
            return h2FileKey != null ? Arrays.copyOf(h2FileKey, h2FileKey.length) : null;
        }

        public VaultMeta getTargetMeta() {
            return targetMeta;
        }

        public Path getUploadDir() {
            return uploadDir;
        }

        public void wipe() {
            VaultCrypto.wipe(h2FileKey);
        }
    }

    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();

    private static Path dataDir = Paths.get("./data").toAbsolutePath().normalize();
    private static VaultMeta activeMeta = VaultMeta.disabledMeta();
    private static byte[] dek;
    private static byte[] fileKey;
    private static char[] h2FileKey;
    private static boolean unlockedWithRecovery;
    private static boolean envAutoUnlocked;
    private static volatile boolean transitionInProgress;
    private static volatile TransitionRequest pendingTransition;
    private static volatile Runnable transitionTrigger;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                wipeKeysOnly();
            }
        }, "vault-key-wiper"));
    }

    private VaultKeyHolder() {
    }

    public static void configureDataDir(Path dir) {
        LOCK.writeLock().lock();
        try {
            if (dir != null) {
                dataDir = dir.toAbsolutePath().normalize();
            }
            activeMeta = VaultMeta.loadOrDisabled(dataDir);
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    public static Path getDataDir() {
        LOCK.readLock().lock();
        try {
            return dataDir;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static VaultMeta reloadMeta() {
        LOCK.writeLock().lock();
        try {
            activeMeta = VaultMeta.loadOrDisabled(dataDir);
            return activeMeta;
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    public static VaultMeta getActiveMeta() {
        LOCK.readLock().lock();
        try {
            return activeMeta;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isEnabled() {
        LOCK.readLock().lock();
        try {
            return activeMeta != null && activeMeta.isEnabled();
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isH2Encrypted() {
        LOCK.readLock().lock();
        try {
            return activeMeta != null && activeMeta.isEnabled() && activeMeta.isH2Encrypted();
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isUnlocked() {
        LOCK.readLock().lock();
        try {
            return dek != null && fileKey != null && h2FileKey != null;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isSealed() {
        LOCK.readLock().lock();
        try {
            return activeMeta != null && activeMeta.isEnabled() && dek == null;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isEnvAutoUnlocked() {
        LOCK.readLock().lock();
        try {
            return envAutoUnlocked;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static boolean isUnlockedWithRecovery() {
        LOCK.readLock().lock();
        try {
            return unlockedWithRecovery;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    /**
     * Try to unlock using either the Master Password or the Recovery Key.
     * Caller should wipe {@code secret} immediately after this call.
     */
    public static boolean unlockWithSecret(char[] secret, boolean viaEnv) {
        if (secret == null || secret.length == 0) {
            return false;
        }
        LOCK.writeLock().lock();
        try {
            activeMeta = VaultMeta.loadOrDisabled(dataDir);
            if (!activeMeta.isEnabled()) {
                return true;
            }
            int iterations = activeMeta.getKdfIterations() > 0
                    ? activeMeta.getKdfIterations() : VaultCrypto.DEFAULT_KDF_ITERATIONS;

            byte[] unwrapped = VaultCrypto.unwrapDekWithPassword(
                    activeMeta.getWrappedDekByPassword(), secret, activeMeta.decodePasswordSalt(), iterations);
            boolean viaRecovery = false;
            if (unwrapped == null && activeMeta.getWrappedDekByRecovery() != null) {
                unwrapped = VaultCrypto.unwrapDekWithRecovery(
                        activeMeta.getWrappedDekByRecovery(), secret, activeMeta.decodeRecoverySalt(), iterations);
                viaRecovery = unwrapped != null;
            }
            if (unwrapped == null) {
                return false;
            }
            installDekLocked(unwrapped, viaRecovery, viaEnv);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    /** Verify a master password or recovery key against the currently active metadata without mutating keys. */
    public static boolean verifySecret(char[] secret) {
        if (secret == null || secret.length == 0) {
            return false;
        }
        LOCK.readLock().lock();
        try {
            if (activeMeta == null || !activeMeta.isEnabled()) {
                return false;
            }
            int iterations = activeMeta.getKdfIterations() > 0
                    ? activeMeta.getKdfIterations() : VaultCrypto.DEFAULT_KDF_ITERATIONS;
            byte[] test = VaultCrypto.unwrapDekWithPassword(
                    activeMeta.getWrappedDekByPassword(), secret, activeMeta.decodePasswordSalt(), iterations);
            if (test != null) {
                VaultCrypto.wipe(test);
                return true;
            }
            if (activeMeta.getWrappedDekByRecovery() != null) {
                test = VaultCrypto.unwrapDekWithRecovery(
                        activeMeta.getWrappedDekByRecovery(), secret, activeMeta.decodeRecoverySalt(), iterations);
                if (test != null) {
                    VaultCrypto.wipe(test);
                    return true;
                }
            }
            return false;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    /** Install a freshly created DEK & metadata into memory (used when enabling encryption). */
    public static void installEnabledVault(byte[] newDek, VaultMeta newMeta) throws GeneralSecurityException {
        LOCK.writeLock().lock();
        try {
            activeMeta = newMeta;
            installDekLocked(Arrays.copyOf(newDek, newDek.length), false, false);
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    /** Create updated metadata with a rotated master password & fresh recovery key while preserving the same DEK. */
    public static VaultMeta buildRotatedMeta(char[] newPassword, String newRecoveryKey) throws GeneralSecurityException {
        LOCK.readLock().lock();
        try {
            if (dek == null || activeMeta == null || !activeMeta.isEnabled()) {
                throw new IllegalStateException("数据保险库未处于已解锁状态");
            }
            byte[] pwdSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
            byte[] recSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
            int iterations = VaultCrypto.DEFAULT_KDF_ITERATIONS;

            VaultMeta updated = new VaultMeta();
            updated.setVersion(VaultMeta.CURRENT_VERSION);
            updated.setEnabled(true);
            updated.setH2Encrypted(activeMeta.isH2Encrypted());
            updated.setKdfAlgorithm(VaultCrypto.KDF_ALGORITHM);
            updated.setKdfIterations(iterations);
            updated.setPasswordSalt(Base64.getEncoder().encodeToString(pwdSalt));
            updated.setRecoverySalt(Base64.getEncoder().encodeToString(recSalt));
            updated.setWrappedDekByPassword(VaultCrypto.wrapDekWithPassword(dek, newPassword, pwdSalt, iterations));
            char[] recChars = newRecoveryKey.toCharArray();
            try {
                updated.setWrappedDekByRecovery(VaultCrypto.wrapDekWithRecovery(dek, recChars, recSalt, iterations));
            } finally {
                VaultCrypto.wipe(recChars);
            }
            updated.setCreatedAt(activeMeta.getCreatedAt());
            return updated;
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static void updateActiveMeta(VaultMeta meta) {
        LOCK.writeLock().lock();
        try {
            activeMeta = meta != null ? meta : VaultMeta.disabledMeta();
            if (!activeMeta.isEnabled()) {
                wipeKeysLocked();
            }
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    /** Immediately wipe all keys from RAM (put vault back into sealed state). */
    public static void seal() {
        LOCK.writeLock().lock();
        try {
            wipeKeysLocked();
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    /** Returns a defensive copy of the 256-bit file key. Caller MUST wipe it after use. */
    public static byte[] copyFileKey() {
        LOCK.readLock().lock();
        try {
            if (fileKey == null) {
                return null;
            }
            return Arrays.copyOf(fileKey, fileKey.length);
        } finally {
            LOCK.readLock().unlock();
        }
    }

    /** Returns a defensive copy of the derived H2 file encryption password. Caller MUST wipe it after use. */
    public static char[] copyH2FileKey() {
        LOCK.readLock().lock();
        try {
            if (h2FileKey == null) {
                return null;
            }
            return Arrays.copyOf(h2FileKey, h2FileKey.length);
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static void setTransitionTrigger(Runnable trigger) {
        transitionTrigger = trigger;
    }

    public static boolean isTransitionInProgress() {
        return transitionInProgress;
    }

    public static void setTransitionInProgress(boolean inProgress) {
        transitionInProgress = inProgress;
    }

    public static void scheduleTransition(TransitionRequest request) {
        pendingTransition = request;
        transitionInProgress = true;
        Runnable trigger = transitionTrigger;
        if (trigger != null) {
            trigger.run();
        }
    }

    public static TransitionRequest pollPendingTransition() {
        TransitionRequest req = pendingTransition;
        pendingTransition = null;
        return req;
    }

    private static void installDekLocked(byte[] newDek, boolean viaRecovery, boolean viaEnv)
            throws GeneralSecurityException {
        byte[] derivedFile = VaultCrypto.deriveFileKey(newDek);
        char[] derivedH2 = VaultCrypto.deriveH2FilePassword(newDek);
        wipeKeysLocked();
        dek = newDek;
        fileKey = derivedFile;
        h2FileKey = derivedH2;
        unlockedWithRecovery = viaRecovery;
        envAutoUnlocked = viaEnv;
    }

    private static void wipeKeysOnly() {
        LOCK.writeLock().lock();
        try {
            wipeKeysLocked();
        } finally {
            LOCK.writeLock().unlock();
        }
    }

    private static void wipeKeysLocked() {
        VaultCrypto.wipe(dek);
        VaultCrypto.wipe(fileKey);
        VaultCrypto.wipe(h2FileKey);
        dek = null;
        fileKey = null;
        h2FileKey = null;
        unlockedWithRecovery = false;
        envAutoUnlocked = false;
    }
}
