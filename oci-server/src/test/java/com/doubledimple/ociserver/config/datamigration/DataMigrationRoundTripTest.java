package com.doubledimple.ociserver.config.datamigration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataMigrationRoundTripTest {

    @TempDir
    Path tempDir;

    private static final String TEST_PEM = "-----BEGIN PRIVATE KEY-----\nTEST-KEY-CONTENT\n-----END PRIVATE KEY-----\n";

    @Test
    void exportSkipsRuntimeTablesAndImportSucceedsIntoUsedTarget() throws Exception {
        Path sourceDir = Files.createDirectory(tempDir.resolve("source-keys"));
        Path targetDir = Files.createDirectory(tempDir.resolve("target-keys"));
        Path sourceKey = sourceDir.resolve("source.pem");
        Files.write(sourceKey, TEST_PEM.getBytes(StandardCharsets.UTF_8));

        DataSource sourceDs = createH2Schema("src_" + UUID.randomUUID().toString().replace("-", ""));
        DataSource targetDs = createH2Schema("dst_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate src = new JdbcTemplate(sourceDs);
        JdbcTemplate dst = new JdbcTemplate(targetDs);

        // Source has runtime/log rows AND real business rows (including CLOB and config tables).
        src.update("INSERT INTO AUDIT_LOGS (USERNAME, TITLE, STATUS) VALUES ('admin', 'src-login', 1)");
        src.update("INSERT INTO APP_MESSAGE (SUBJECT, CONTENT_TEXT, READ_STATUS) VALUES ('src-msg', 'hello', 0)");
        src.update("INSERT INTO APP_VERSION (CURRENT_VERSION, LATEST_VERSION, DEPLOY_TYPE) VALUES ('5.7.102', '5.7.102', 'DOCKER')");
        src.update("INSERT INTO LOGIN_FAILURE_STATE (IP_ADDRESS, UNKNOWN_USERNAME_COUNT, WRONG_PASSWORD_COUNT, LAST_FAILURE_TIME) "
                + "VALUES ('1.2.3.4', 0, 1, TIMESTAMP '2026-12-14 01:00:00')");
        src.update("INSERT INTO BAN_RECORD (IP_ADDRESS, STATUS, CREATE_TIME) VALUES ('5.6.7.8', 1, TIMESTAMP '2026-12-14 01:00:00')");
        src.update("INSERT INTO SERVER_METRICS (SERVER_ID) VALUES ('probe-1')");
        src.update("INSERT INTO OPEN_BOOT_LOCK (TASK_ID, CLOUD_TYPE, STATUS) VALUES ('task-1', 1, 'PROCESSING')");
        src.update("INSERT INTO AI_CHAT_HISTORY (USER_ID, ROLE, CONTENT, CREATED_AT) "
                + "VALUES ('1', 'user', 'hi', TIMESTAMP '2026-12-14 01:00:00')");
        src.update("INSERT INTO CONSOLE_CONNECTIONS (INSTANCE_ID, TENANT_ID, CONNECTION_ID, PRIVATE_KEY_PATH, CLOUD_TYPE) "
                + "VALUES ('ocid1.inst', 10, 'ocid1.conn', '/old/key.pem', 1)");
        src.update("INSERT INTO OCI_MULTIPART_UPLOAD_RECORD (TENANT_ID, CLOUD_TYPE, BUCKET_NAME, OBJECT_NAME, UPLOAD_ID) "
                + "VALUES (10, 1, 'bucket-a', 'object-a', 'upload-1')");

        src.update("INSERT INTO TENANT (ID, USER_NAME, KEY_FILE, CLOUD_TYPE, EMAIL_ENABLE, TRANSFER_STATUS, IS_ACTIVE) "
                + "VALUES (10, 'oci-user', ?, 1, 0, 0, TRUE)", sourceKey.toString());
        src.update("INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (5, 'note-5', 'line1\nline2')");
        src.update("INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, CONFIG_ENABLED) VALUES ('shared.key', 'src-val', TRUE)");
        src.update("INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, CONFIG_ENABLED) VALUES ('only.src', 'new-val', TRUE)");
        src.update("INSERT INTO SYSTEM_KV_STORE (KEY_NAME, LOCAL_VALUE) VALUES ('ip_whitelist', '{\"enabled\":true}')");
        src.update("INSERT INTO SYSTEM_KV_STORE (KEY_NAME, LOCAL_VALUE) VALUES ('src_kv', 'kv-value-line1\nline2')");
        src.update("INSERT INTO NGINX_SETTING (SETTING_KEY, SETTING_VALUE) VALUES ('global.json', '{\"from\":\"src\"}')");
        src.update("INSERT INTO NGINX_SETTING (SETTING_KEY, SETTING_VALUE) VALUES ('extra.json', '{\"from\":\"src-extra\"}')");

        // Target is a freshly started instance that has already been logged into and configured.
        dst.update("INSERT INTO AUDIT_LOGS (USERNAME, TITLE, STATUS) VALUES ('admin', 'dst-login', 1)");
        dst.update("INSERT INTO APP_MESSAGE (SUBJECT, CONTENT_TEXT, READ_STATUS) VALUES ('dst-msg', 'started', 0)");
        dst.update("INSERT INTO APP_VERSION (CURRENT_VERSION, LATEST_VERSION, DEPLOY_TYPE) VALUES ('v-5.7.102', 'v-5.7.102', 'SSH')");
        dst.update("INSERT INTO LOGIN_FAILURE_STATE (IP_ADDRESS, UNKNOWN_USERNAME_COUNT, WRONG_PASSWORD_COUNT, LAST_FAILURE_TIME) "
                + "VALUES ('1.2.3.4', 0, 2, TIMESTAMP '2026-12-15 01:00:00')");
        dst.update("INSERT INTO BAN_RECORD (IP_ADDRESS, STATUS, CREATE_TIME) VALUES ('9.9.9.9', 1, TIMESTAMP '2026-12-15 01:00:00')");
        dst.update("INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, CONFIG_ENABLED) VALUES ('shared.key', 'dst-val', TRUE)");
        dst.update("INSERT INTO SYSTEM_KV_STORE (KEY_NAME, LOCAL_VALUE) VALUES ('ip_whitelist', '{\"enabled\":false}')");
        dst.update("INSERT INTO NGINX_SETTING (SETTING_KEY, SETTING_VALUE) VALUES ('global.json', '{\"from\":\"dst\"}')");

        DatabaseExportService exporter = createExporter(src, sourceDir);
        ByteArrayOutputStream sqlStream = exporter.exportDatabaseToStream();
        String sql = new String(sqlStream.toByteArray(), StandardCharsets.UTF_8);

        assertFalse(sql.contains("INSERT INTO AUDIT_LOGS "));
        assertFalse(sql.contains("INSERT INTO APP_MESSAGE "));
        assertFalse(sql.contains("INSERT INTO APP_VERSION "));
        assertFalse(sql.contains("INSERT INTO LOGIN_FAILURE_STATE "));
        assertFalse(sql.contains("INSERT INTO BAN_RECORD "));
        assertFalse(sql.contains("INSERT INTO SERVER_METRICS "));
        assertFalse(sql.contains("INSERT INTO OPEN_BOOT_LOCK "));
        assertFalse(sql.contains("INSERT INTO AI_CHAT_HISTORY "));
        assertFalse(sql.contains("INSERT INTO CONSOLE_CONNECTIONS "));
        assertFalse(sql.contains("INSERT INTO OCI_MULTIPART_UPLOAD_RECORD "));
        assertTrue(sql.contains("INSERT INTO TENANT "));
        assertTrue(sql.contains("INSERT INTO MEMOS "));

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);
        MigrationImportResult result = importer.importAutoWithResult(sql, null);

        assertEquals(2, result.getFormatVersion());
        assertEquals(5, result.getImportedRows());
        assertEquals(3, result.getPreservedRows());

        // Existing target runtime/log rows and natural-key configs are untouched.
        assertEquals("dst-login", dst.queryForObject("SELECT TITLE FROM AUDIT_LOGS WHERE ID = 1", String.class));
        assertEquals("dst-msg", dst.queryForObject("SELECT SUBJECT FROM APP_MESSAGE WHERE ID = 1", String.class));
        assertEquals("SSH", dst.queryForObject("SELECT DEPLOY_TYPE FROM APP_VERSION WHERE ID = 1", String.class));
        assertEquals("dst-val", dst.queryForObject("SELECT CONFIG_VALUE FROM SYSTEM_CONFIG WHERE CONFIG_KEY = 'shared.key'", String.class));
        assertEquals("new-val", dst.queryForObject("SELECT CONFIG_VALUE FROM SYSTEM_CONFIG WHERE CONFIG_KEY = 'only.src'", String.class));
        assertEquals("{\"enabled\":false}", dst.queryForObject("SELECT LOCAL_VALUE FROM SYSTEM_KV_STORE WHERE KEY_NAME = 'ip_whitelist'", String.class));
        assertEquals("kv-value-line1\nline2", dst.queryForObject("SELECT LOCAL_VALUE FROM SYSTEM_KV_STORE WHERE KEY_NAME = 'src_kv'", String.class));
        assertEquals("{\"from\":\"dst\"}", dst.queryForObject("SELECT SETTING_VALUE FROM NGINX_SETTING WHERE SETTING_KEY = 'global.json'", String.class));
        assertEquals("{\"from\":\"src-extra\"}", dst.queryForObject("SELECT SETTING_VALUE FROM NGINX_SETTING WHERE SETTING_KEY = 'extra.json'", String.class));

        // Restored tenant key file exists inside targetDir.
        String restoredKeyPath = dst.queryForObject("SELECT KEY_FILE FROM TENANT WHERE ID = 10", String.class);
        assertTrue(restoredKeyPath.startsWith(targetDir.toRealPath().toString()));
        assertEquals(TEST_PEM, new String(Files.readAllBytes(java.nio.file.Paths.get(restoredKeyPath)), StandardCharsets.UTF_8));

        // H2 identity repair advanced MEMOS sequence past imported ID=5.
        dst.update("INSERT INTO MEMOS (TITLE, CONTENT) VALUES ('after-import', 'ok')");
        Long nextId = dst.queryForObject("SELECT ID FROM MEMOS WHERE TITLE = 'after-import'", Long.class);
        assertTrue(nextId > 5L);
    }

    @Test
    void legacyBackupWithAuditLogsAndMessagesSkipsRuntimeTables() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("legacy-target-keys"));
        DataSource targetDs = createH2Schema("leg_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate dst = new JdbcTemplate(targetDs);

        dst.update("INSERT INTO AUDIT_LOGS (USERNAME, TITLE, STATUS) VALUES ('admin', 'dst-login', 1)");
        dst.update("INSERT INTO APP_MESSAGE (SUBJECT, CONTENT_TEXT, READ_STATUS) VALUES ('dst-msg', 'started', 0)");
        dst.update("INSERT INTO APP_VERSION (CURRENT_VERSION, LATEST_VERSION, DEPLOY_TYPE) VALUES ('v-5.7.102', 'v-5.7.102', 'SSH')");

        String legacySql = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO AUDIT_LOGS (ID, USERNAME, TITLE, STATUS) VALUES (1, 'admin', 'old-src', 1);\n"
                + "INSERT INTO APP_MESSAGE (ID, SUBJECT, CONTENT_TEXT, READ_STATUS) VALUES (1, 'old-msg', 'body', 0);\n"
                + "INSERT INTO APP_VERSION (ID, CURRENT_VERSION, LATEST_VERSION, DEPLOY_TYPE) VALUES (1, '5.7.102', '5.7.102', 'DOCKER');\n"
                + "INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (3, 'legacy-note', 'kept');\n";

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);
        MigrationImportResult result = importer.importAutoWithResult(legacySql, null);

        assertEquals(1, result.getImportedRows());
        assertEquals(0, result.getPreservedRows());
        assertEquals(1, result.getTables().size());
        assertEquals("MEMOS", result.getTables().get(0).getTable());
        assertEquals("dst-login", dst.queryForObject("SELECT TITLE FROM AUDIT_LOGS WHERE ID = 1", String.class));
        assertEquals("legacy-note", dst.queryForObject("SELECT TITLE FROM MEMOS WHERE ID = 3", String.class));
    }

    @Test
    void backupWithOnlyRuntimeRowsIsRejectedAsInvalidSql() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("empty-target-keys"));
        DataSource targetDs = createH2Schema("emp_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate dst = new JdbcTemplate(targetDs);

        String onlyAudit = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO AUDIT_LOGS (ID, USERNAME, TITLE, STATUS) VALUES (1, 'admin', 'only-log', 1);\n";

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);
        MigrationImportException ex = assertThrows(MigrationImportException.class,
                () -> importer.importAutoWithResult(onlyAudit, null));
        assertEquals("migration.invalidSql", ex.getCode());
        assertEquals("rejected", ex.getOutcome());
        assertEquals("noActiveRows", ex.getDiagnostic());
    }

    @Test
    void nullInDefaultedNotNullAndV1DatesImportCleanly() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("compat-target-keys"));
        DataSource targetDs = createH2Schema("cmp_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate dst = new JdbcTemplate(targetDs);

        String compatSql = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO TENANT (ID, USER_NAME, KEY_FILE, KEY_FILE_CONTENT, CLOUD_TYPE, EMAIL_ENABLE, TRANSFER_STATUS, IS_ACTIVE) "
                + "VALUES (20, 'upgraded-user', NULL, NULL, NULL, NULL, NULL, TRUE);\n"
                + "INSERT INTO SYSTEM_CONFIG (ID, CONFIG_KEY, CONFIG_VALUE, CONFIG_ENABLED, LAST_MODIFIED) "
                + "VALUES (1, 'legacy.flag', 'v', NULL, '2026-12-19T17:05:51');\n"
                + "INSERT INTO VPN_PROXY_RECORD (ID, PROXY_TYPE, PROXY_HOST, PROXY_PORT, AVAILABLE_STATUS, FORCE_PROXY) "
                + "VALUES (7, 'HTTP', '127.0.0.1', 8080, NULL, NULL);\n"
                + "INSERT INTO TENANT_EMAIL_CONFIG (ID, LAST_RESET_DATE) "
                + "VALUES (3, '2026-12-19 00:00:00');\n"
                + "INSERT INTO OCI_SSH_CONN (ID, NAME, REMARK, USERNAME, HOST, PORT, CLOUD_TYPE) "
                + "VALUES (11, NULL, NULL, NULL, '10.0.0.1', 22, NULL);\n";

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);
        MigrationImportResult result = importer.importAutoWithResult(compatSql, null);

        assertEquals(5, result.getImportedRows());
        assertEquals(1, dst.queryForObject("SELECT CLOUD_TYPE FROM TENANT WHERE ID = 20", Integer.class));
        assertEquals(0, dst.queryForObject("SELECT EMAIL_ENABLE FROM TENANT WHERE ID = 20", Integer.class));
        assertEquals(0, dst.queryForObject("SELECT TRANSFER_STATUS FROM TENANT WHERE ID = 20", Integer.class));
        assertEquals(Boolean.FALSE, dst.queryForObject("SELECT CONFIG_ENABLED FROM SYSTEM_CONFIG WHERE CONFIG_KEY = 'legacy.flag'", Boolean.class));
        assertEquals(1, dst.queryForObject("SELECT AVAILABLE_STATUS FROM VPN_PROXY_RECORD WHERE ID = 7", Integer.class));
        assertEquals(0, dst.queryForObject("SELECT FORCE_PROXY FROM VPN_PROXY_RECORD WHERE ID = 7", Integer.class));
        assertEquals(java.sql.Date.valueOf("2026-12-19"),
                dst.queryForObject("SELECT LAST_RESET_DATE FROM TENANT_EMAIL_CONFIG WHERE ID = 3", java.sql.Date.class));
        assertEquals("", dst.queryForObject("SELECT NAME FROM OCI_SSH_CONN WHERE ID = 11", String.class));
        assertEquals("", dst.queryForObject("SELECT REMARK FROM OCI_SSH_CONN WHERE ID = 11", String.class));
        assertEquals("", dst.queryForObject("SELECT USERNAME FROM OCI_SSH_CONN WHERE ID = 11", String.class));
    }

    @Test
    void nonDefaultNotNullStillRejectedWithSafeDiagnostic() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("diag-target-keys"));
        DataSource targetDs = createH2Schema("dia_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate dst = new JdbcTemplate(targetDs);

        String missingTitle = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (9, NULL, 'secret-note-value');\n";

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);
        MigrationImportException ex = assertThrows(MigrationImportException.class,
                () -> importer.importAutoWithResult(missingTitle, null));
        assertEquals("migration.invalidSql", ex.getCode());
        assertEquals("rejected", ex.getOutcome());
        assertTrue(ex.getDiagnostic().contains("MEMOS"));
        assertTrue(ex.getDiagnostic().contains("TITLE"));
        assertFalse(ex.getDiagnostic().contains("secret-note-value"));
    }

    @Test
    void legacyExcludedAndBusinessConflictsRemainRejected() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("conflict-target-keys"));
        DataSource targetDs = createH2Schema("cnf_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcTemplate dst = new JdbcTemplate(targetDs);
        dst.update("INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (1, 'existing', 'stay')");

        DatabaseImportService importer = createImporter(targetDs, dst, targetDir);

        String withLoginUser = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO LOGIN_USER (ID, USERNAME) VALUES (1, 'root');\n";
        MigrationImportException schemaEx = assertThrows(MigrationImportException.class,
                () -> importer.importAutoWithResult(withLoginUser, null));
        assertEquals("migration.schemaMismatch", schemaEx.getCode());
        assertEquals("rejected", schemaEx.getOutcome());

        String duplicateMemo = "-- OCI-START-BACKUP-V2\n"
                + "INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (1, 'conflict', 'boom');\n";
        MigrationImportException dupEx = assertThrows(MigrationImportException.class,
                () -> importer.importAutoWithResult(duplicateMemo, null));
        assertEquals("migration.duplicateData", dupEx.getCode());
        assertEquals("rejected", dupEx.getOutcome());
    }

    @Test
    void excludedTableHelpersMatchExpectedClassification() {
        assertTrue(MigrationSchema.isExcluded("AUDIT_LOGS"));
        assertTrue(MigrationSchema.isExcluded("audit_logs"));
        assertTrue(MigrationSchema.isSkippedOnImport("AUDIT_LOGS"));
        assertTrue(MigrationSchema.isExcluded("LOGIN_USER"));
        assertFalse(MigrationSchema.isSkippedOnImport("LOGIN_USER"));
        assertFalse(MigrationSchema.isExcluded("SYSTEM_KV_STORE"));
        assertFalse(MigrationSchema.isExcluded("NGINX_SETTING"));
        assertFalse(MigrationSchema.isExcluded("TENANT"));
    }

    private DataSource createH2Schema(String dbName) {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", "sa", "");
        ds.setDriverClassName("org.h2.Driver");

        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(ds);
        emf.setPackagesToScan("com.doubledimple.dao.entity");
        HibernateJpaVendorAdapter adapter = new HibernateJpaVendorAdapter();
        adapter.setDatabasePlatform("org.hibernate.dialect.H2Dialect");
        emf.setJpaVendorAdapter(adapter);
        Map<String, Object> props = new HashMap<>();
        props.put("hibernate.hbm2ddl.auto", "create");
        props.put("hibernate.physical_naming_strategy", "org.springframework.boot.orm.jpa.hibernate.SpringPhysicalNamingStrategy");
        emf.setJpaPropertyMap(props);
        emf.afterPropertiesSet();
        emf.destroy();
        return ds;
    }

    private DatabaseExportService createExporter(JdbcTemplate jdbcTemplate, Path keyDir) {
        TenantTableExportHandler tenantHandler = new TenantTableExportHandler();
        ReflectionTestUtils.setField(tenantHandler, "baseFile", keyDir.toString());
        TableExportHandlerRegistry registry = new TableExportHandlerRegistry(Collections.singletonList(tenantHandler));
        StaticApplicationContext context = new StaticApplicationContext();
        context.refresh();
        return new DatabaseExportService(jdbcTemplate, registry, context);
    }

    private DatabaseImportService createImporter(DataSource dataSource, JdbcTemplate jdbcTemplate, Path keyDir) {
        TenantTableExportHandler tenantHandler = new TenantTableExportHandler();
        ReflectionTestUtils.setField(tenantHandler, "baseFile", keyDir.toString());
        TableExportHandlerRegistry registry = new TableExportHandlerRegistry(Collections.singletonList(tenantHandler));
        return new DatabaseImportService(jdbcTemplate, registry, new DataSourceTransactionManager(dataSource));
    }
}
