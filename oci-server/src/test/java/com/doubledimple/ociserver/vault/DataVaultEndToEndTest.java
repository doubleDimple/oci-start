package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultFileStore;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import com.doubledimple.ocicommon.vault.VaultMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of Data Vault cryptography, file store transparency/migration,
 * and lossless H2 database encryption/decryption round-trip.
 */
class DataVaultEndToEndTest {

    @AfterEach
    void tearDown() {
        VaultKeyHolder.updateActiveMeta(VaultMeta.disabledMeta());
        VaultKeyHolder.seal();
    }

    @Test
    void cryptoEnvelopeSupportsPasswordAndRecoveryKeyAndRejectsWrongSecret() throws Exception {
        byte[] dek = VaultCrypto.generateDek();
        byte[] pwdSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
        byte[] recSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
        String recoveryKey = VaultCrypto.generateRecoveryKey();

        char[] goodPwd = "MyStrongVault2026!".toCharArray();
        char[] wrongPwd = "WrongPassword123".toCharArray();
        char[] recChars = recoveryKey.toCharArray();

        String wrappedPwd = VaultCrypto.wrapDekWithPassword(dek, goodPwd, pwdSalt, 10_000);
        String wrappedRec = VaultCrypto.wrapDekWithRecovery(dek, recChars, recSalt, 10_000);

        byte[] unwrapped1 = VaultCrypto.unwrapDekWithPassword(wrappedPwd, goodPwd, pwdSalt, 10_000);
        assertArrayEquals(dek, unwrapped1);

        assertNull(VaultCrypto.unwrapDekWithPassword(wrappedPwd, wrongPwd, pwdSalt, 10_000));

        // Recovery key check is whitespace/case tolerant
        char[] messyRec = ("  " + recoveryKey.toLowerCase() + "  ").toCharArray();
        byte[] unwrapped2 = VaultCrypto.unwrapDekWithRecovery(wrappedRec, messyRec, recSalt, 10_000);
        assertArrayEquals(dek, unwrapped2);
    }

    @Test
    void fileStoreEncryptsNewFilesReadsLegacyPlaintextAndMigratesLosslessly(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path uploadDir = dataDir.resolve("upload");
        Files.createDirectories(uploadDir);
        VaultKeyHolder.configureDataDir(dataDir);

        // 1. Legacy plaintext PEM exists before Vault is enabled
        Path legacyPem = uploadDir.resolve("legacy_key.pem");
        String pemBody = "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAtestLegacyKey\n-----END RSA PRIVATE KEY-----\n";
        Files.write(legacyPem, pemBody.getBytes(StandardCharsets.UTF_8));
        assertFalse(VaultFileStore.isEncryptedFile(legacyPem));

        // 2. Enable Vault in memory
        byte[] dek = VaultCrypto.generateDek();
        VaultMeta meta = createMeta(dek, "VaultPass2026");
        VaultMeta.save(dataDir, meta);
        VaultKeyHolder.installEnabledVault(dek, meta);

        // Legacy plaintext is STILL transparently readable before migration
        assertEquals(pemBody, VaultFileStore.readDecryptedString(legacyPem));

        // 3. Migrate directory -> encrypt
        byte[] fileKey = VaultKeyHolder.copyFileKey();
        VaultFileStore.MigrationReport encReport = VaultFileStore.migrateDirectory(uploadDir, true, fileKey);
        assertEquals(1, encReport.getConvertedCount());
        assertTrue(VaultFileStore.isEncryptedFile(legacyPem));

        // Raw disk bytes are ciphertext garbage and do NOT contain plaintext PEM
        byte[] rawDisk = Files.readAllBytes(legacyPem);
        assertTrue(VaultCrypto.hasMagicHeader(rawDisk));
        assertFalse(new String(rawDisk, StandardCharsets.ISO_8859_1).contains("BEGIN RSA PRIVATE KEY"));

        // Decrypted read in RAM still matches exact original PEM
        assertEquals(pemBody, VaultFileStore.readDecryptedString(legacyPem));

        // Materialized ephemeral key works and wipes itself on close
        Path tempMaterialized;
        try (VaultFileStore.TempKeyHandle handle = VaultFileStore.materializeForExternalProcess(legacyPem, "test-ssh")) {
            assertTrue(handle.isTemporary());
            tempMaterialized = handle.getPath();
            assertEquals(pemBody, new String(Files.readAllBytes(tempMaterialized), StandardCharsets.UTF_8));
        }
        assertFalse(Files.exists(tempMaterialized));

        // 4. Write brand-new key while enabled -> automatically encrypted on disk
        Path newPem = uploadDir.resolve("new_key.pem");
        String newBody = "-----BEGIN PRIVATE KEY-----\nBRAND_NEW_SECRET\n-----END PRIVATE KEY-----\n";
        VaultFileStore.writeString(newPem, newBody);
        assertTrue(VaultFileStore.isEncryptedFile(newPem));
        assertFalse(new String(Files.readAllBytes(newPem), StandardCharsets.ISO_8859_1).contains("BRAND_NEW_SECRET"));
        assertEquals(newBody, VaultFileStore.readDecryptedString(newPem));

        // 5. Disable Vault -> migrate directory back to plaintext losslessly
        VaultFileStore.MigrationReport decReport = VaultFileStore.migrateDirectory(uploadDir, false, fileKey);
        assertEquals(2, decReport.getConvertedCount());
        assertFalse(VaultFileStore.isEncryptedFile(legacyPem));
        assertFalse(VaultFileStore.isEncryptedFile(newPem));
        assertEquals(pemBody, new String(Files.readAllBytes(legacyPem), StandardCharsets.UTF_8));
        assertEquals(newBody, new String(Files.readAllBytes(newPem), StandardCharsets.UTF_8));
        VaultCrypto.wipe(fileKey);
    }

    @Test
    void h2DatabaseEncryptsAndDecryptsInPlaceWithZeroDataLoss(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("h2data");
        Files.createDirectories(dataDir);
        String dbName = "vps_db";
        String user = "oci-start-sa_admin";
        String pass = "DbPass!2026";
        String marker = "UNIQUE_TENANT_SECRET_PAYLOAD_987654321";

        // 1. Create ordinary plaintext H2 database with existing user data
        String plainUrl = "jdbc:h2:file:" + dataDir.resolve(dbName) + ";TRACE_LEVEL_FILE=0";
        Class.forName("org.h2.Driver");
        try (Connection conn = DriverManager.getConnection(plainUrl, user, pass);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t_check (id INT PRIMARY KEY, secret VARCHAR(255))");
            st.execute("INSERT INTO t_check (id, secret) VALUES (1, '" + marker + "')");
        }

        Path mvDb = dataDir.resolve(dbName + ".mv.db");
        assertTrue(VaultH2Migrator.isPlaintextH2File(mvDb));
        assertTrue(new String(Files.readAllBytes(mvDb), StandardCharsets.ISO_8859_1).contains(marker));

        // 2. Encrypt H2 database in-place
        byte[] dek = VaultCrypto.generateDek();
        char[] h2Key = VaultCrypto.deriveH2FilePassword(dek);
        VaultH2Migrator.encryptDatabase(dataDir, dbName, h2Key, user, pass);

        // Disk file is no longer plaintext H2 and leaks ZERO plaintext payload!
        assertFalse(VaultH2Migrator.isPlaintextH2File(mvDb));
        assertFalse(new String(Files.readAllBytes(mvDb), StandardCharsets.ISO_8859_1).contains(marker));

        // Opening WITHOUT the vault key must fail (even for root!)
        assertThrows(Exception.class, () -> {
            try (Connection ignored = DriverManager.getConnection(plainUrl + ";IFEXISTS=TRUE", user, pass)) {
                fail("Should not open encrypted H2 database without vault key");
            }
        });

        // Opening WITH CIPHER=AES + derived H2 key returns exact original data
        String encUrl = VaultH2Migrator.buildEffectiveH2Url(plainUrl, true);
        try (Connection conn = DriverManager.getConnection(encUrl, user, new String(h2Key) + " " + pass);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT secret FROM t_check WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals(marker, rs.getString(1));
        }

        // 3. Turn OFF Vault -> decrypt H2 database back to plaintext with zero data loss
        VaultH2Migrator.decryptDatabase(dataDir, dbName, h2Key, user, pass);
        assertTrue(VaultH2Migrator.isPlaintextH2File(mvDb));
        try (Connection conn = DriverManager.getConnection(plainUrl + ";IFEXISTS=TRUE", user, pass);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT secret FROM t_check WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals(marker, rs.getString(1));
        }
        VaultCrypto.wipe(h2Key);
    }

    private static VaultMeta createMeta(byte[] dek, String password) throws Exception {
        byte[] pwdSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
        byte[] recSalt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES);
        String rec = VaultCrypto.generateRecoveryKey();
        VaultMeta meta = new VaultMeta();
        meta.setVersion(VaultMeta.CURRENT_VERSION);
        meta.setEnabled(true);
        meta.setH2Encrypted(true);
        meta.setKdfIterations(10_000);
        meta.setPasswordSalt(Base64.getEncoder().encodeToString(pwdSalt));
        meta.setRecoverySalt(Base64.getEncoder().encodeToString(recSalt));
        meta.setWrappedDekByPassword(VaultCrypto.wrapDekWithPassword(dek, password.toCharArray(), pwdSalt, 10_000));
        meta.setWrappedDekByRecovery(VaultCrypto.wrapDekWithRecovery(dek, rec.toCharArray(), recSalt, 10_000));
        return meta;
    }
}
