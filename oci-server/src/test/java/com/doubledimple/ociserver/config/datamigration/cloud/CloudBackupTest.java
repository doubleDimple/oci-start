package com.doubledimple.ociserver.config.datamigration.cloud;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.config.datamigration.DatabaseExportService;
import com.doubledimple.ociserver.config.datamigration.DatabaseImportService;
import com.doubledimple.ociserver.config.datamigration.MigrationImportException;
import com.doubledimple.ociserver.config.datamigration.MigrationImportResult;
import com.doubledimple.ociserver.config.datamigration.TableExportHandlerRegistry;
import com.doubledimple.ociserver.config.datamigration.TenantTableExportHandler;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudBackupTest {

    @TempDir
    Path tempDir;

    @Test
    void cryptoRoundTripDetectsWrongPassphraseAndTampering() throws Exception {
        String sql = "-- OCI-START-BACKUP-V2\nINSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (1, 'hello', 'world');\n";
        byte[] encrypted = CloudBackupCrypto.encryptSql(sql, "MyStrongPass#2026");
        String envelope = new String(encrypted, StandardCharsets.UTF_8);

        assertTrue(CloudBackupCrypto.isCloudEnvelope(envelope));
        assertEquals(sql, CloudBackupCrypto.decryptSql(envelope, "MyStrongPass#2026"));

        MigrationImportException wrongPass = assertThrows(MigrationImportException.class,
                () -> CloudBackupCrypto.decryptSql(envelope, "WrongPass#2026"));
        assertEquals("migration.invalidKey", wrongPass.getCode());

        // Tamper one character in DATA line -> GCM auth tag must fail.
        int dataIdx = envelope.indexOf("DATA:") + 8;
        char orig = envelope.charAt(dataIdx);
        String tampered = envelope.substring(0, dataIdx) + (orig == 'A' ? 'B' : 'A') + envelope.substring(dataIdx + 1);
        MigrationImportException tamperEx = assertThrows(MigrationImportException.class,
                () -> CloudBackupCrypto.decryptSql(tampered, "MyStrongPass#2026"));
        assertEquals("migration.invalidKey", tamperEx.getCode());

        assertThrows(CloudBackupModels.CloudBackupException.class,
                () -> CloudBackupCrypto.encryptSql(sql, "short"));
    }

    @Test
    void endpointGuardBlocksMetadataAndRespectsPrivateToggle() {
        assertThrows(CloudBackupModels.CloudBackupException.class,
                () -> CloudEndpointGuard.validateAndNormalize("http://169.254.169.254/latest", true));
        assertThrows(CloudBackupModels.CloudBackupException.class,
                () -> CloudEndpointGuard.validateAndNormalize("http://100.100.100.200", true));
        assertThrows(CloudBackupModels.CloudBackupException.class,
                () -> CloudEndpointGuard.validateAndNormalize("http://127.0.0.1:9000", false));
        assertEquals("http://127.0.0.1:9000",
                CloudEndpointGuard.validateAndNormalize("http://127.0.0.1:9000/", true).toString());
    }

    @Test
    void s3ClientAndCloudBackupServiceEndToEndRoundTripWithRetention() throws Exception {
        Map<String, byte[]> bucketStore = new ConcurrentHashMap<>();
        HttpServer mockS3 = startMockS3Server("test-bucket", bucketStore);
        try {
            int port = mockS3.getAddress().getPort();
            Path srcKeyDir = Files.createDirectory(tempDir.resolve("s3-src-keys"));
            Path dstKeyDir = Files.createDirectory(tempDir.resolve("s3-dst-keys"));
            Path pem = srcKeyDir.resolve("tenant.pem");
            String pemBody = "-----BEGIN PRIVATE KEY-----\nCLOUD-TEST-PEM\n-----END PRIVATE KEY-----\n";
            Files.write(pem, pemBody.getBytes(StandardCharsets.UTF_8));

            DataSource srcDs = createH2Schema("csrc_" + UUID.randomUUID().toString().replace("-", ""));
            DataSource dstDs = createH2Schema("cdst_" + UUID.randomUUID().toString().replace("-", ""));
            JdbcTemplate srcJdbc = new JdbcTemplate(srcDs);
            JdbcTemplate dstJdbc = new JdbcTemplate(dstDs);

            srcJdbc.update("INSERT INTO TENANT (ID, USER_NAME, KEY_FILE, CLOUD_TYPE, EMAIL_ENABLE, TRANSFER_STATUS, IS_ACTIVE) "
                    + "VALUES (42, 'cloud-user', ?, 1, 0, 0, TRUE)", pem.toString());
            srcJdbc.update("INSERT INTO MEMOS (ID, TITLE, CONTENT) VALUES (9, 'cloud-note', 'saved-in-s3')");
            srcJdbc.update("INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, CONFIG_ENABLED) VALUES ('cloud.only', 'yes', TRUE)");

            // Seed an older backup to verify maxRetain=1 prunes it while keeping unrelated objects untouched.
            bucketStore.put("oci-start/oci-start_backup_20250101_000000.enc", "old".getBytes(StandardCharsets.UTF_8));
            bucketStore.put("oci-start/unrelated.txt", "keep-me".getBytes(StandardCharsets.UTF_8));

            SystemKVStoreRepository kvRepo = inMemoryKvRepository();
            DatabaseExportService exporter = createExporter(srcJdbc, srcKeyDir);
            DatabaseImportService importer = createImporter(dstDs, dstJdbc, dstKeyDir);
            CloudBackupService service = new CloudBackupService(kvRepo, exporter, importer);

            CloudBackupModels.StorageProfile draft = new CloudBackupModels.StorageProfile();
            draft.setName("Local MinIO");
            draft.setProvider("minio");
            draft.setProtocol("s3");
            draft.setEndpoint("http://127.0.0.1:" + port);
            draft.setRegion("us-east-1");
            draft.setBucket("test-bucket");
            draft.setPrefix("oci-start");
            draft.setAccessKey("AKIA_TEST");
            draft.setSecretKey("SECRET_TEST_123456");
            draft.setPathStyle(true);
            draft.setAllowPrivateNetwork(true);
            draft.setBackupPassphrase("BackupSecret#2026");
            draft.setAutoBackupEnabled(true);
            draft.setScheduleType("daily");
            draft.setScheduleHour(3);
            draft.setMaxRetain(1);

            service.testProfile(draft);
            CloudBackupModels.StorageProfileView saved = service.saveProfile(draft);
            assertNotNull(saved.getId());
            assertTrue(saved.isSecretKeySet());
            assertTrue(saved.isPassphraseSet());
            assertEquals("oci-start/", saved.getPrefix());

            Map<String, Object> uploaded = service.uploadBackupNow(saved.getId(), null);
            String uploadedKey = (String) uploaded.get("key");
            assertTrue(uploadedKey.startsWith("oci-start/oci-start_backup_"));
            assertEquals(1, uploaded.get("pruned"));
            assertFalse(bucketStore.containsKey("oci-start/oci-start_backup_20250101_000000.enc"));
            assertTrue(bucketStore.containsKey("oci-start/unrelated.txt"));

            List<CloudBackupModels.RemoteBackupObject> listed = service.listRemoteBackups(saved.getId());
            assertEquals(2, listed.size());

            byte[] downloaded = service.downloadRemoteBackup(saved.getId(), uploadedKey);
            assertArrayEquals(bucketStore.get(uploadedKey), downloaded);

            MigrationImportResult restored = service.restoreFromRemoteBackup(saved.getId(), uploadedKey, null);
            assertEquals(3, restored.getImportedRows());
            assertEquals("saved-in-s3", dstJdbc.queryForObject("SELECT CONTENT FROM MEMOS WHERE ID = 9", String.class));
            String restoredKeyPath = dstJdbc.queryForObject("SELECT KEY_FILE FROM TENANT WHERE ID = 42", String.class);
            assertEquals(pemBody, new String(Files.readAllBytes(java.nio.file.Paths.get(restoredKeyPath)), StandardCharsets.UTF_8));

            service.deleteRemoteBackup(saved.getId(), uploadedKey);
            assertFalse(bucketStore.containsKey(uploadedKey));
        } finally {
            mockS3.stop(0);
        }
    }

    @Test
    void webDavClientRoundTripWorksAgainstMockServer() throws Exception {
        Map<String, byte[]> davStore = new ConcurrentHashMap<>();
        HttpServer mockDav = startMockWebDavServer(davStore);
        try {
            int port = mockDav.getAddress().getPort();
            CloudBackupModels.StorageProfile profile = new CloudBackupModels.StorageProfile();
            profile.setProtocol("webdav");
            profile.setEndpoint("http://127.0.0.1:" + port + "/dav");
            profile.setBucket("backups");
            profile.setAccessKey("admin");
            profile.setSecretKey("pass1234");
            profile.setAllowPrivateNetwork(true);

            WebDavStorageClient client = new WebDavStorageClient(profile);
            client.testConnection();
            byte[] data = "dav-encrypted-payload".getBytes(StandardCharsets.UTF_8);
            client.putObject("oci-start/test.enc", data, "application/octet-stream");
            assertArrayEquals(data, client.getObject("oci-start/test.enc", 1024 * 1024));

            List<CloudBackupModels.RemoteBackupObject> list = client.listObjects("oci-start/");
            assertEquals(1, list.size());
            assertEquals("test.enc", list.get(0).getName());

            client.deleteObject("oci-start/test.enc");
            assertTrue(davStore.isEmpty());
        } finally {
            mockDav.stop(0);
        }
    }

    @Test
    void schedulerEvaluationRespectsHourDayAndDeduplication() {
        CloudBackupModels.StorageProfile profile = new CloudBackupModels.StorageProfile();
        profile.setAutoBackupEnabled(true);
        profile.setScheduleType("weekly");
        profile.setScheduleHour(4);
        profile.setScheduleDayOfWeek(DayOfWeek.MONDAY.getValue());

        ZonedDateTime monday4 = ZonedDateTime.of(2026, 12, 21, 4, 5, 0, 0, ZoneOffset.UTC);
        ZonedDateTime tuesday4 = ZonedDateTime.of(2026, 12, 22, 4, 5, 0, 0, ZoneOffset.UTC);
        assertTrue(CloudBackupScheduler.shouldRunNow(profile, monday4));
        assertFalse(CloudBackupScheduler.shouldRunNow(profile, tuesday4));

        profile.setLastBackupAt(Instant.from(monday4).toString());
        assertFalse(CloudBackupScheduler.shouldRunNow(profile, monday4));
    }

    private static HttpServer startMockS3Server(String expectedBucket, Map<String, byte[]> store) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.startsWith("AWS4-HMAC-SHA256 ")) {
                send(exchange, 403, "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String prefixPath = "/" + expectedBucket;
            if (!path.equals(prefixPath) && !path.startsWith(prefixPath + "/")) {
                send(exchange, 404, "text/plain", "NoSuchBucket".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String key = path.length() > prefixPath.length() + 1 ? path.substring(prefixPath.length() + 1) : "";
            String method = exchange.getRequestMethod();
            if ("PUT".equals(method)) {
                store.put(key, readAll(exchange.getRequestBody()));
                send(exchange, 200, "text/plain", new byte[0]);
            } else if ("GET".equals(method) && key.isEmpty()) {
                StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListBucketResult>");
                for (Map.Entry<String, byte[]> entry : store.entrySet()) {
                    xml.append("<Contents><Key>").append(entry.getKey()).append("</Key>")
                            .append("<Size>").append(entry.getValue().length).append("</Size>")
                            .append("<LastModified>2026-12-19T12:00:00.000Z</LastModified>")
                            .append("<ETag>\"abc\"</ETag></Contents>");
                }
                xml.append("</ListBucketResult>");
                send(exchange, 200, "application/xml", xml.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("GET".equals(method)) {
                byte[] data = store.get(key);
                if (data == null) send(exchange, 404, "text/plain", "NotFound".getBytes(StandardCharsets.UTF_8));
                else send(exchange, 200, "application/octet-stream", data);
            } else if ("DELETE".equals(method)) {
                store.remove(key);
                send(exchange, 204, "text/plain", new byte[0]);
            } else {
                send(exchange, 405, "text/plain", new byte[0]);
            }
        });
        server.start();
        return server;
    }

    private static HttpServer startMockWebDavServer(Map<String, byte[]> store) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dav", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.startsWith("Basic ")) {
                send(exchange, 401, "text/plain", "Unauthorized".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("MKCOL".equals(method)) {
                send(exchange, 201, "text/plain", new byte[0]);
            } else if ("PUT".equals(method)) {
                store.put(path, readAll(exchange.getRequestBody()));
                send(exchange, 201, "text/plain", new byte[0]);
            } else if ("GET".equals(method)) {
                byte[] data = store.get(path);
                if (data == null) send(exchange, 404, "text/plain", new byte[0]);
                else send(exchange, 200, "application/octet-stream", data);
            } else if ("DELETE".equals(method)) {
                store.remove(path);
                send(exchange, 204, "text/plain", new byte[0]);
            } else if ("PROPFIND".equals(method)) {
                StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">");
                xml.append("<d:response><d:href>").append(path).append("</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>");
                for (Map.Entry<String, byte[]> entry : store.entrySet()) {
                    if (entry.getKey().startsWith(path)) {
                        xml.append("<d:response><d:href>").append(entry.getKey()).append("</d:href>")
                                .append("<d:propstat><d:prop><d:resourcetype/>")
                                .append("<d:getcontentlength>").append(entry.getValue().length).append("</d:getcontentlength>")
                                .append("<d:getlastmodified>Sat, 19 Dec 2026 12:00:00 GMT</d:getlastmodified>")
                                .append("</d:prop></d:propstat></d:response>");
                    }
                }
                xml.append("</d:multistatus>");
                send(exchange, 207, "application/xml", xml.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                send(exchange, 405, "text/plain", new byte[0]);
            }
        });
        server.start();
        return server;
    }

    private static void send(HttpExchange ex, int status, String contentType, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            ex.getResponseBody().write(body);
        }
        ex.close();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static SystemKVStoreRepository inMemoryKvRepository() {
        Map<String, SystemKVStore> db = new ConcurrentHashMap<>();
        return (SystemKVStoreRepository) Proxy.newProxyInstance(
                SystemKVStoreRepository.class.getClassLoader(),
                new Class<?>[]{SystemKVStoreRepository.class},
                (proxy, method, args) -> {
                    if ("findByKey".equals(method.getName())) {
                        return Optional.ofNullable(db.get(args[0]));
                    }
                    if ("save".equals(method.getName())) {
                        SystemKVStore entity = (SystemKVStore) args[0];
                        db.put(entity.getKey(), entity);
                        return entity;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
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
