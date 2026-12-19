package com.doubledimple.ociserver.config.datamigration.cloud;

import java.util.List;

/** Unified storage transport for S3-compatible clouds, self-hosted open-source S3 platforms, and WebDAV. */
public interface BackupStorageClient {
    void testConnection();
    void putObject(String key, byte[] data, String contentType);
    byte[] getObject(String key, int maxBytes);
    List<CloudBackupModels.RemoteBackupObject> listObjects(String prefix);
    void deleteObject(String key);
}
