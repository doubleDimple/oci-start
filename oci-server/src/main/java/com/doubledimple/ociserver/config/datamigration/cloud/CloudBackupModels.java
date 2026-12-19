package com.doubledimple.ociserver.config.datamigration.cloud;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** Models for cloud/self-hosted object storage backup profiles and remote backup entries. */
public final class CloudBackupModels {
    private CloudBackupModels() {}

    @Data
    public static class StorageProfile {
        private String id;
        private String name;
        /** Preset ID: r2, aws_s3, oci_s3, aliyun_oss, tencent_cos, huawei_obs, qiniu_kodo, backblaze_b2, minio, rustfs, garage, seaweedfs, custom_s3, webdav. */
        private String provider;
        /** Protocol: "s3" or "webdav". */
        private String protocol;
        private String endpoint;
        private String region;
        private String bucket;
        private String prefix;
        private String accessKey;
        private String secretKey;
        private boolean pathStyle;
        private boolean allowPrivateNetwork;
        /** Optional passphrase for AES-256-GCM PBKDF2 cloud backups (required for scheduled auto-backups). */
        private String backupPassphrase;
        private boolean autoBackupEnabled;
        /** "daily" or "weekly". */
        private String scheduleType;
        /** Hour of day 0..23. */
        private int scheduleHour;
        /** ISO day of week 1..7 (Mon..Sun), used when scheduleType == "weekly". */
        private int scheduleDayOfWeek;
        /** Maximum number of managed backup objects to retain (0 = unlimited). */
        private int maxRetain;
        private String lastBackupAt;
        private String lastBackupStatus;
        private String lastBackupMessage;
        private String lastBackupObjectKey;
        private String updatedAt;
    }

    /** Public view returned to clients: never exposes raw secretKey or backupPassphrase. */
    @Data
    public static class StorageProfileView {
        private String id;
        private String name;
        private String provider;
        private String protocol;
        private String endpoint;
        private String region;
        private String bucket;
        private String prefix;
        private String accessKey;
        private boolean secretKeySet;
        private boolean pathStyle;
        private boolean allowPrivateNetwork;
        private boolean passphraseSet;
        private boolean autoBackupEnabled;
        private String scheduleType;
        private int scheduleHour;
        private int scheduleDayOfWeek;
        private int maxRetain;
        private String lastBackupAt;
        private String lastBackupStatus;
        private String lastBackupMessage;
        private String lastBackupObjectKey;
        private String updatedAt;

        public static StorageProfileView from(StorageProfile p) {
            StorageProfileView v = new StorageProfileView();
            v.setId(p.getId());
            v.setName(p.getName());
            v.setProvider(p.getProvider());
            v.setProtocol(p.getProtocol());
            v.setEndpoint(p.getEndpoint());
            v.setRegion(p.getRegion());
            v.setBucket(p.getBucket());
            v.setPrefix(p.getPrefix());
            v.setAccessKey(p.getAccessKey());
            v.setSecretKeySet(p.getSecretKey() != null && !p.getSecretKey().isEmpty());
            v.setPathStyle(p.isPathStyle());
            v.setAllowPrivateNetwork(p.isAllowPrivateNetwork());
            v.setPassphraseSet(p.getBackupPassphrase() != null && !p.getBackupPassphrase().isEmpty());
            v.setAutoBackupEnabled(p.isAutoBackupEnabled());
            v.setScheduleType(p.getScheduleType());
            v.setScheduleHour(p.getScheduleHour());
            v.setScheduleDayOfWeek(p.getScheduleDayOfWeek());
            v.setMaxRetain(p.getMaxRetain());
            v.setLastBackupAt(p.getLastBackupAt());
            v.setLastBackupStatus(p.getLastBackupStatus());
            v.setLastBackupMessage(p.getLastBackupMessage());
            v.setLastBackupObjectKey(p.getLastBackupObjectKey());
            v.setUpdatedAt(p.getUpdatedAt());
            return v;
        }
    }

    @Data
    public static class ProfileListEnvelope {
        private List<StorageProfile> profiles = new ArrayList<>();
    }

    @Data
    public static class RemoteBackupObject {
        private String key;
        private String name;
        private long size;
        private String lastModified;
        private String etag;
    }

    public static class CloudBackupException extends RuntimeException {
        private final String code;

        public CloudBackupException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String getCode() { return code; }
    }
}
