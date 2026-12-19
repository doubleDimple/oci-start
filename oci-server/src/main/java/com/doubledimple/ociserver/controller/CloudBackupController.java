package com.doubledimple.ociserver.controller;

import com.doubledimple.ociserver.config.datamigration.MigrationImportException;
import com.doubledimple.ociserver.config.datamigration.MigrationImportResult;
import com.doubledimple.ociserver.config.datamigration.cloud.CloudBackupModels;
import com.doubledimple.ociserver.config.datamigration.cloud.CloudBackupService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** REST API for multi-platform object storage backup & restore (S3-compatible + open-source S3 + WebDAV). */
@Slf4j
@RestController
@RequestMapping("/migration/cloud")
public class CloudBackupController extends BaseController {

    @Resource
    private CloudBackupService cloudBackupService;

    @GetMapping("/profiles")
    public ResponseEntity<Map<String, Object>> listProfiles(HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("profiles", cloudBackupService.listProfiles());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    @PostMapping("/profiles")
    public ResponseEntity<Map<String, Object>> saveProfile(@RequestBody CloudBackupModels.StorageProfile profile,
                                                           HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            CloudBackupModels.StorageProfileView saved = cloudBackupService.saveProfile(profile);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("profile", saved);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    @DeleteMapping("/profiles/{id}")
    public ResponseEntity<Map<String, Object>> deleteProfile(@PathVariable("id") String id,
                                                             HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            cloudBackupService.deleteProfile(id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    @PostMapping("/profiles/test")
    public ResponseEntity<Map<String, Object>> testProfile(@RequestBody CloudBackupModels.StorageProfile profile,
                                                           HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            cloudBackupService.testProfile(profile);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    @PostMapping("/backup")
    public ResponseEntity<Map<String, Object>> backupNow(@RequestBody Map<String, String> payload,
                                                         HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            String profileId = payload == null ? null : payload.get("profileId");
            String passphrase = payload == null ? null : payload.get("passphrase");
            Map<String, Object> uploaded = cloudBackupService.uploadBackupNow(profileId, passphrase);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("backup", uploaded);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    @GetMapping("/objects")
    public ResponseEntity<Map<String, Object>> listObjects(@RequestParam("profileId") String profileId,
                                                           HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            List<CloudBackupModels.RemoteBackupObject> objects = cloudBackupService.listRemoteBackups(profileId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("objects", objects);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    @GetMapping("/download")
    public ResponseEntity<byte[]> downloadObject(@RequestParam("profileId") String profileId,
                                                 @RequestParam("key") String key,
                                                 HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            byte[] data = cloudBackupService.downloadRemoteBackup(profileId, key);
            int slash = key.lastIndexOf('/');
            String filename = (slash >= 0 ? key.substring(slash + 1) : key).replaceAll("[^A-Za-z0-9._-]", "_");
            if (filename.isEmpty()) filename = "oci-start_backup.enc";
            String encoded = URLEncoder.encode(filename, "UTF-8").replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(data.length)
                    .body(data);
        } catch (CloudBackupModels.CloudBackupException e) {
            return ResponseEntity.badRequest()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return ResponseEntity.status(500)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
                    .body("下载远端备份失败".getBytes(StandardCharsets.UTF_8));
        }
    }

    @PostMapping("/restore")
    public ResponseEntity<Map<String, Object>> restoreObject(@RequestBody Map<String, String> payload,
                                                             HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            String profileId = payload == null ? null : payload.get("profileId");
            String key = payload == null ? null : payload.get("key");
            String passphrase = payload == null ? null : payload.get("passphrase");
            MigrationImportResult result = cloudBackupService.restoreFromRemoteBackup(profileId, key, passphrase);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("formatVersion", result.getFormatVersion());
            body.put("importedRows", result.getImportedRows());
            body.put("preservedRows", result.getPreservedRows());
            body.put("tables", result.getTables());
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        } catch (MigrationImportException e) {
            if (e.getDiagnostic() != null && !e.getDiagnostic().isEmpty()) {
                log.warn("云端备份恢复未完成: {} / {} ({})", e.getCode(), e.getOutcome(), e.getDiagnostic());
            } else {
                log.warn("云端备份恢复未完成: {} / {}", e.getCode(), e.getOutcome());
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", e.getCode());
            body.put("outcome", e.getOutcome());
            return ResponseEntity.status("unknown".equals(e.getOutcome()) ? 500 : 400)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (Exception e) {
            log.warn("云端备份恢复未收到确定的事务结果");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", "migration.importFailed");
            body.put("outcome", "unknown");
            return ResponseEntity.status(500).header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        }
    }

    @DeleteMapping("/objects")
    public ResponseEntity<Map<String, Object>> deleteObject(@RequestParam("profileId") String profileId,
                                                            @RequestParam("key") String key,
                                                            HttpServletRequest request) {
        SystemSettingsApiController.guardSecurityWrite(request);
        try {
            cloudBackupService.deleteRemoteBackup(profileId, key);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (CloudBackupModels.CloudBackupException e) {
            return cloudError(400, e.getCode(), e.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> cloudError(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("error", code);
        body.put("message", message);
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }
}
