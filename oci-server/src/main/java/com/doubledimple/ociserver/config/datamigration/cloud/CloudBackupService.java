package com.doubledimple.ociserver.config.datamigration.cloud;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.config.datamigration.DatabaseExportService;
import com.doubledimple.ociserver.config.datamigration.DatabaseImportService;
import com.doubledimple.ociserver.config.datamigration.MigrationImportException;
import com.doubledimple.ociserver.config.datamigration.MigrationImportResult;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages object storage profiles (S3-compatible clouds, self-hosted open-source S3, WebDAV) and
 * orchestrates encrypted upload, listing, download, retention pruning, and transactional restore.
 */
@Slf4j
@Service
public class CloudBackupService {
    public static final String KV_KEY = "cloud_backup_profiles_v1";
    private static final int MAX_PROFILES = 20;
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final String MANAGED_FILE_PREFIX = "oci-start_backup_";
    private static final String MANAGED_FILE_SUFFIX = ".enc";

    private final SystemKVStoreRepository kvRepository;
    private final DatabaseExportService exportService;
    private final DatabaseImportService importService;
    private final ObjectMapper objectMapper;

    public CloudBackupService(SystemKVStoreRepository kvRepository,
                              DatabaseExportService exportService,
                              DatabaseImportService importService) {
        this.kvRepository = kvRepository;
        this.exportService = exportService;
        this.importService = importService;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public synchronized List<CloudBackupModels.StorageProfileView> listProfiles() {
        List<CloudBackupModels.StorageProfile> raw = loadProfiles();
        List<CloudBackupModels.StorageProfileView> views = new ArrayList<>(raw.size());
        for (CloudBackupModels.StorageProfile p : raw) {
            views.add(CloudBackupModels.StorageProfileView.from(p));
        }
        return views;
    }

    public synchronized CloudBackupModels.StorageProfileView saveProfile(CloudBackupModels.StorageProfile input) {
        if (input == null) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "存储配置不能为空");
        }
        List<CloudBackupModels.StorageProfile> profiles = loadProfiles();
        CloudBackupModels.StorageProfile existing = null;
        if (input.getId() != null && !input.getId().trim().isEmpty()) {
            for (CloudBackupModels.StorageProfile item : profiles) {
                if (input.getId().trim().equals(item.getId())) {
                    existing = item;
                    break;
                }
            }
        }
        if (existing == null && profiles.size() >= MAX_PROFILES) {
            throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "最多可配置 " + MAX_PROFILES + " 个对象存储目标");
        }

        CloudBackupModels.StorageProfile target = existing == null ? new CloudBackupModels.StorageProfile() : existing;
        if (existing == null) {
            target.setId(UUID.randomUUID().toString());
        }

        String name = trimOrEmpty(input.getName());
        if (name.isEmpty() || name.length() > 80) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "配置名称不能为空且不能超过 80 字符");
        }
        String protocol = normalizeProtocol(input.getProtocol(), input.getProvider());
        String provider = trimOrEmpty(input.getProvider()).isEmpty()
                ? ("webdav".equals(protocol) ? "webdav" : "custom_s3")
                : input.getProvider().trim().toLowerCase(Locale.ROOT);
        String endpoint = CloudEndpointGuard.validateAndNormalize(input.getEndpoint(), input.isAllowPrivateNetwork()).toString();
        String bucket = trimOrEmpty(input.getBucket());
        if ("s3".equals(protocol)) {
            if (bucket.isEmpty() || !bucket.matches("[a-zA-Z0-9._-]{1,128}")) {
                throw new CloudBackupModels.CloudBackupException("cloud.invalidBucket", "Bucket 名称格式不正确");
            }
        }
        String prefix = normalizePrefix(input.getPrefix());
        String accessKey = trimOrEmpty(input.getAccessKey());
        if (accessKey.isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidCredentials",
                    "webdav".equals(protocol) ? "WebDAV 用户名不能为空" : "Access Key 不能为空");
        }

        String secretKey = input.getSecretKey() != null && !input.getSecretKey().isEmpty()
                ? input.getSecretKey() : (existing != null ? existing.getSecretKey() : "");
        if (secretKey == null || secretKey.isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidCredentials",
                    "webdav".equals(protocol) ? "WebDAV 密码不能为空" : "Secret Key 不能为空");
        }

        String passphrase = input.getBackupPassphrase() != null && !input.getBackupPassphrase().trim().isEmpty()
                ? input.getBackupPassphrase().trim()
                : (existing != null ? existing.getBackupPassphrase() : "");
        if (passphrase != null && !passphrase.isEmpty()) {
            CloudBackupCrypto.validatePassphrase(passphrase);
        }
        if (input.isAutoBackupEnabled() && (passphrase == null || passphrase.isEmpty())) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidPassphrase", "开启自动备份前必须先设置至少 8 位备份加密口令");
        }

        String scheduleType = "weekly".equalsIgnoreCase(input.getScheduleType()) ? "weekly" : "daily";
        int scheduleHour = Math.max(0, Math.min(23, input.getScheduleHour()));
        int scheduleDay = input.getScheduleDayOfWeek() < 1 || input.getScheduleDayOfWeek() > 7 ? 1 : input.getScheduleDayOfWeek();
        int maxRetain = Math.max(0, Math.min(200, input.getMaxRetain()));

        target.setName(name);
        target.setProvider(provider);
        target.setProtocol(protocol);
        target.setEndpoint(endpoint);
        target.setRegion(trimOrEmpty(input.getRegion()).isEmpty() ? "auto" : input.getRegion().trim());
        target.setBucket(bucket);
        target.setPrefix(prefix);
        target.setAccessKey(accessKey);
        target.setSecretKey(secretKey);
        target.setPathStyle(input.isPathStyle());
        target.setAllowPrivateNetwork(input.isAllowPrivateNetwork());
        target.setBackupPassphrase(passphrase);
        target.setAutoBackupEnabled(input.isAutoBackupEnabled());
        target.setScheduleType(scheduleType);
        target.setScheduleHour(scheduleHour);
        target.setScheduleDayOfWeek(scheduleDay);
        target.setMaxRetain(maxRetain);
        target.setUpdatedAt(Instant.now().toString());

        if (existing == null) {
            profiles.add(target);
        }
        persistProfiles(profiles);
        return CloudBackupModels.StorageProfileView.from(target);
    }

    public synchronized void deleteProfile(String id) {
        if (id == null || id.trim().isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.notFound", "配置 ID 不能为空");
        }
        List<CloudBackupModels.StorageProfile> profiles = loadProfiles();
        boolean removed = profiles.removeIf(p -> id.trim().equals(p.getId()));
        if (!removed) {
            throw new CloudBackupModels.CloudBackupException("cloud.notFound", "未找到指定的对象存储配置");
        }
        persistProfiles(profiles);
    }

    public void testProfile(CloudBackupModels.StorageProfile draft) {
        if (draft == null) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "测试配置不能为空");
        }
        CloudBackupModels.StorageProfile effective = copyForTest(draft);
        createClient(effective).testConnection();
    }

    public Map<String, Object> uploadBackupNow(String profileId, String passphraseOverride) {
        CloudBackupModels.StorageProfile profile = requireProfile(profileId);
        String passphrase = passphraseOverride != null && !passphraseOverride.trim().isEmpty()
                ? passphraseOverride.trim() : profile.getBackupPassphrase();
        CloudBackupCrypto.validatePassphrase(passphrase);

        String prefix = normalizePrefix(profile.getPrefix());
        String fileName = MANAGED_FILE_PREFIX + FILE_TS.format(LocalDateTime.now()) + MANAGED_FILE_SUFFIX;
        String objectKey = prefix + fileName;

        try {
            ByteArrayOutputStream sqlStream = exportService.exportDatabaseToStream();
            String sql = new String(sqlStream.toByteArray(), StandardCharsets.UTF_8);
            byte[] encrypted = CloudBackupCrypto.encryptSql(sql, passphrase);

            BackupStorageClient client = createClient(profile);
            client.putObject(objectKey, encrypted, "application/octet-stream");

            int pruned = pruneOldBackups(client, prefix, profile.getMaxRetain());
            updateLastStatus(profile.getId(), "success", "已上传 " + fileName + (pruned > 0 ? "（已清理 " + pruned + " 份旧备份）" : ""), objectKey);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("key", objectKey);
            result.put("name", fileName);
            result.put("size", encrypted.length);
            result.put("pruned", pruned);
            result.put("uploadedAt", Instant.now().toString());
            log.info("云端对象存储加密备份上传成功: profile={}, key={}, size={}B, pruned={}", profile.getName(), objectKey, encrypted.length, pruned);
            return result;
        } catch (CloudBackupModels.CloudBackupException e) {
            updateLastStatus(profile.getId(), "failed", e.getMessage(), null);
            throw e;
        } catch (Exception e) {
            String msg = "云端备份失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            updateLastStatus(profile.getId(), "failed", msg, null);
            throw new CloudBackupModels.CloudBackupException("cloud.uploadFailed", msg);
        }
    }

    public List<CloudBackupModels.RemoteBackupObject> listRemoteBackups(String profileId) {
        CloudBackupModels.StorageProfile profile = requireProfile(profileId);
        String prefix = normalizePrefix(profile.getPrefix());
        List<CloudBackupModels.RemoteBackupObject> items = new ArrayList<>(createClient(profile).listObjects(prefix));
        items.sort(Comparator.comparing(
                (CloudBackupModels.RemoteBackupObject o) -> o.getLastModified() == null ? "" : o.getLastModified()
        ).thenComparing(o -> o.getName() == null ? "" : o.getName()).reversed());
        return items;
    }

    public byte[] downloadRemoteBackup(String profileId, String objectKey) {
        CloudBackupModels.StorageProfile profile = requireProfile(profileId);
        String cleanKey = validateObjectKey(objectKey, normalizePrefix(profile.getPrefix()));
        return createClient(profile).getObject(cleanKey, DatabaseImportService.MAX_UPLOAD_BYTES);
    }

    public MigrationImportResult restoreFromRemoteBackup(String profileId, String objectKey, String passphraseOverride) {
        CloudBackupModels.StorageProfile profile = requireProfile(profileId);
        String cleanKey = validateObjectKey(objectKey, normalizePrefix(profile.getPrefix()));
        byte[] rawBytes = createClient(profile).getObject(cleanKey, DatabaseImportService.MAX_UPLOAD_BYTES);
        String content;
        try {
            content = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawBytes))
                    .toString();
        } catch (Exception e) {
            throw new MigrationImportException("migration.invalidFile", "rejected", "cloud:nonUtf8Object");
        }

        String effectiveSecret = passphraseOverride != null && !passphraseOverride.trim().isEmpty()
                ? passphraseOverride.trim() : profile.getBackupPassphrase();

        if (CloudBackupCrypto.isCloudEnvelope(content)) {
            String sql = CloudBackupCrypto.decryptSql(content, effectiveSecret);
            return importService.importAutoWithResult(sql, null);
        }
        return importService.importEncryptedStrict(content, effectiveSecret);
    }

    public void deleteRemoteBackup(String profileId, String objectKey) {
        CloudBackupModels.StorageProfile profile = requireProfile(profileId);
        String cleanKey = validateObjectKey(objectKey, normalizePrefix(profile.getPrefix()));
        createClient(profile).deleteObject(cleanKey);
        log.info("已删除远端对象存储备份: profile={}, key={}", profile.getName(), cleanKey);
    }

    synchronized List<CloudBackupModels.StorageProfile> snapshotEnabledAutoProfiles() {
        List<CloudBackupModels.StorageProfile> result = new ArrayList<>();
        for (CloudBackupModels.StorageProfile p : loadProfiles()) {
            if (p.isAutoBackupEnabled()) result.add(p);
        }
        return result;
    }

    private int pruneOldBackups(BackupStorageClient client, String prefix, int maxRetain) {
        if (maxRetain <= 0) return 0;
        try {
            List<CloudBackupModels.RemoteBackupObject> all = client.listObjects(prefix);
            List<CloudBackupModels.RemoteBackupObject> managed = new ArrayList<>();
            for (CloudBackupModels.RemoteBackupObject item : all) {
                if (item.getKey() == null || item.getName() == null) continue;
                if (item.getKey().startsWith(prefix)
                        && item.getName().startsWith(MANAGED_FILE_PREFIX)
                        && item.getName().endsWith(MANAGED_FILE_SUFFIX)) {
                    managed.add(item);
                }
            }
            if (managed.size() <= maxRetain) return 0;
            managed.sort(Comparator.comparing(
                    (CloudBackupModels.RemoteBackupObject o) -> o.getName() == null ? "" : o.getName()
            ).reversed());
            int deleted = 0;
            for (int i = maxRetain; i < managed.size(); i++) {
                client.deleteObject(managed.get(i).getKey());
                deleted++;
            }
            return deleted;
        } catch (Exception e) {
            log.warn("自动清理旧云端备份未完成: {}", e.getClass().getSimpleName());
            return 0;
        }
    }

    private synchronized void updateLastStatus(String profileId, String status, String message, String objectKey) {
        List<CloudBackupModels.StorageProfile> profiles = loadProfiles();
        for (CloudBackupModels.StorageProfile p : profiles) {
            if (profileId.equals(p.getId())) {
                p.setLastBackupAt(Instant.now().toString());
                p.setLastBackupStatus(status);
                p.setLastBackupMessage(message == null ? "" : (message.length() > 240 ? message.substring(0, 240) : message));
                if (objectKey != null) p.setLastBackupObjectKey(objectKey);
                persistProfiles(profiles);
                return;
            }
        }
    }

    private synchronized CloudBackupModels.StorageProfile copyForTest(CloudBackupModels.StorageProfile draft) {
        CloudBackupModels.StorageProfile copy = new CloudBackupModels.StorageProfile();
        CloudBackupModels.StorageProfile saved = null;
        if (draft.getId() != null && !draft.getId().trim().isEmpty()) {
            for (CloudBackupModels.StorageProfile item : loadProfiles()) {
                if (draft.getId().trim().equals(item.getId())) {
                    saved = item;
                    break;
                }
            }
        }
        copy.setProtocol(normalizeProtocol(draft.getProtocol(), draft.getProvider()));
        copy.setProvider(draft.getProvider());
        copy.setEndpoint(draft.getEndpoint());
        copy.setRegion(draft.getRegion());
        copy.setBucket(draft.getBucket());
        copy.setPrefix(normalizePrefix(draft.getPrefix()));
        copy.setAccessKey(trimOrEmpty(draft.getAccessKey()).isEmpty() && saved != null ? saved.getAccessKey() : draft.getAccessKey());
        copy.setSecretKey(draft.getSecretKey() != null && !draft.getSecretKey().isEmpty()
                ? draft.getSecretKey() : (saved != null ? saved.getSecretKey() : ""));
        copy.setPathStyle(draft.isPathStyle());
        copy.setAllowPrivateNetwork(draft.isAllowPrivateNetwork());
        return copy;
    }

    private synchronized CloudBackupModels.StorageProfile requireProfile(String profileId) {
        if (profileId == null || profileId.trim().isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.notFound", "请先选择对象存储配置");
        }
        for (CloudBackupModels.StorageProfile p : loadProfiles()) {
            if (profileId.trim().equals(p.getId())) return p;
        }
        throw new CloudBackupModels.CloudBackupException("cloud.notFound", "对象存储配置不存在");
    }

    protected BackupStorageClient createClient(CloudBackupModels.StorageProfile profile) {
        String protocol = normalizeProtocol(profile.getProtocol(), profile.getProvider());
        return "webdav".equals(protocol) ? new WebDavStorageClient(profile) : new S3CompatibleStorageClient(profile);
    }

    private List<CloudBackupModels.StorageProfile> loadProfiles() {
        Optional<SystemKVStore> record = kvRepository.findByKey(KV_KEY);
        if (!record.isPresent() || record.get().getLocalValue() == null || record.get().getLocalValue().trim().isEmpty()) {
            return new ArrayList<>();
        }
        try {
            CloudBackupModels.ProfileListEnvelope env = objectMapper.readValue(
                    record.get().getLocalValue(), CloudBackupModels.ProfileListEnvelope.class);
            return env.getProfiles() == null ? new ArrayList<CloudBackupModels.StorageProfile>() : new ArrayList<>(env.getProfiles());
        } catch (Exception e) {
            log.warn("读取对象存储备份配置失败，将返回空列表: {}", e.getClass().getSimpleName());
            return new ArrayList<>();
        }
    }

    private void persistProfiles(List<CloudBackupModels.StorageProfile> profiles) {
        try {
            CloudBackupModels.ProfileListEnvelope env = new CloudBackupModels.ProfileListEnvelope();
            env.setProfiles(profiles);
            String json = objectMapper.writeValueAsString(env);
            SystemKVStore store = kvRepository.findByKey(KV_KEY).orElseGet(SystemKVStore::new);
            store.setKey(KV_KEY);
            store.setLocalValue(json);
            store.setRemark("Object storage backup profiles");
            kvRepository.save(store);
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.saveFailed", "保存对象存储配置失败");
        }
    }

    static String normalizePrefix(String raw) {
        if (raw == null) return "";
        String p = raw.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.contains("..")) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "对象前缀不能包含 .. 路径跳转");
        }
        return p.isEmpty() ? "" : (p + "/");
    }

    static String validateObjectKey(String rawKey, String expectedPrefix) {
        if (rawKey == null || rawKey.trim().isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "对象路径不能为空");
        }
        String key = rawKey.trim().replace('\\', '/');
        while (key.startsWith("/")) key = key.substring(1);
        if (key.contains("..") || key.endsWith("/")) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "非法的对象路径");
        }
        if (!expectedPrefix.isEmpty() && !key.startsWith(expectedPrefix)) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidInput", "对象路径超出当前备份前缀范围");
        }
        return key;
    }

    private static String normalizeProtocol(String protocol, String provider) {
        if ("webdav".equalsIgnoreCase(protocol) || "webdav".equalsIgnoreCase(provider)) return "webdav";
        return "s3";
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
