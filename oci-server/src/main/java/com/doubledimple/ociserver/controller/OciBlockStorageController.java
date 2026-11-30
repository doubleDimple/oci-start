package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.service.oracle.OciBlockStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.Map;

/**
 * OCI 块存储与快照管理接口：
 * 独立数据盘 (Block Volumes)、引导卷 (Boot Volumes) 与快照备份 (Backups)。
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/block-storage")
public class OciBlockStorageController extends BaseController {

    @Resource
    private OciBlockStorageService ociBlockStorageService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(ociBlockStorageService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询块存储与快照总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询块存储与快照总览失败"));
        }
    }

    @PostMapping("/volume/create")
    public ApiResponse createBlockVolume(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.createBlockVolume(
                    readLong(body, "tenantId"),
                    readStr(body, "compartmentId"),
                    readStr(body, "availabilityDomain"),
                    readStr(body, "displayName"),
                    readLong(body, "sizeInGBs"),
                    readLong(body, "vpusPerGB"),
                    readStr(body, "volumeBackupId")
            ));
        } catch (Exception e) {
            log.warn("创建数据盘失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建数据盘失败"));
        }
    }

    @PostMapping("/volume/update")
    public ApiResponse updateBlockVolume(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.updateBlockVolume(
                    readLong(body, "tenantId"),
                    readStr(body, "volumeId"),
                    readStr(body, "displayName"),
                    readLong(body, "sizeInGBs"),
                    readLong(body, "vpusPerGB")
            ));
        } catch (Exception e) {
            log.warn("更新数据盘失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新数据盘失败"));
        }
    }

    @PostMapping("/volume/delete")
    public ApiResponse deleteBlockVolume(@RequestBody Map<String, Object> body) {
        try {
            ociBlockStorageService.deleteBlockVolume(readLong(body, "tenantId"), readStr(body, "volumeId"));
            return ApiResponse.success("已提交删除数据盘请求");
        } catch (Exception e) {
            log.warn("删除数据盘失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除数据盘失败"));
        }
    }

    @PostMapping("/volume/attach")
    public ApiResponse attachBlockVolume(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.attachBlockVolume(
                    readLong(body, "tenantId"),
                    readStr(body, "volumeId"),
                    readStr(body, "instanceId"),
                    readStr(body, "displayName"),
                    readBool(body, "isReadOnly", false),
                    readBool(body, "isShareable", false)
            ));
        } catch (Exception e) {
            log.warn("挂载数据盘失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "挂载数据盘失败"));
        }
    }

    @PostMapping("/volume/detach")
    public ApiResponse detachBlockVolume(@RequestBody Map<String, Object> body) {
        try {
            ociBlockStorageService.detachBlockVolume(readLong(body, "tenantId"), readStr(body, "attachmentId"));
            return ApiResponse.success("已提交卸载数据盘请求");
        } catch (Exception e) {
            log.warn("卸载数据盘失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "卸载数据盘失败"));
        }
    }

    @PostMapping("/volume-backup/create")
    public ApiResponse createVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.createVolumeBackup(
                    readLong(body, "tenantId"),
                    readStr(body, "volumeId"),
                    readStr(body, "displayName"),
                    readStr(body, "type")
            ));
        } catch (Exception e) {
            log.warn("创建数据盘备份失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建数据盘备份失败"));
        }
    }

    @PostMapping("/volume-backup/delete")
    public ApiResponse deleteVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            ociBlockStorageService.deleteVolumeBackup(readLong(body, "tenantId"), readStr(body, "backupId"));
            return ApiResponse.success("已删除数据盘备份");
        } catch (Exception e) {
            log.warn("删除数据盘备份失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除数据盘备份失败"));
        }
    }

    @PostMapping("/volume-backup/copy")
    public ApiResponse copyVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.copyVolumeBackup(
                    readLong(body, "tenantId"),
                    readStr(body, "backupId"),
                    readStr(body, "destinationRegion"),
                    readStr(body, "displayName")
            ));
        } catch (Exception e) {
            log.warn("跨区复制数据盘备份失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "跨区复制数据盘备份失败"));
        }
    }

    @PostMapping("/boot-volume/update")
    public ApiResponse updateBootVolume(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.updateBootVolume(
                    readLong(body, "tenantId"),
                    readStr(body, "bootVolumeId"),
                    readStr(body, "displayName"),
                    readLong(body, "sizeInGBs"),
                    readLong(body, "vpusPerGB")
            ));
        } catch (Exception e) {
            log.warn("更新引导卷失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新引导卷失败"));
        }
    }

    @PostMapping("/boot-volume/delete")
    public ApiResponse deleteBootVolume(@RequestBody Map<String, Object> body) {
        try {
            ociBlockStorageService.deleteBootVolume(readLong(body, "tenantId"), readStr(body, "bootVolumeId"));
            return ApiResponse.success("已提交删除引导卷请求");
        } catch (Exception e) {
            log.warn("删除引导卷失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除引导卷失败"));
        }
    }

    @PostMapping("/boot-backup/create")
    public ApiResponse createBootVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.createBootVolumeBackup(
                    readLong(body, "tenantId"),
                    readStr(body, "bootVolumeId"),
                    readStr(body, "displayName"),
                    readStr(body, "type")
            ));
        } catch (Exception e) {
            log.warn("创建引导卷快照失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建引导卷快照失败"));
        }
    }

    @PostMapping("/boot-backup/delete")
    public ApiResponse deleteBootVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            ociBlockStorageService.deleteBootVolumeBackup(readLong(body, "tenantId"), readStr(body, "backupId"));
            return ApiResponse.success("已删除引导卷快照");
        } catch (Exception e) {
            log.warn("删除引导卷快照失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除引导卷快照失败"));
        }
    }

    @PostMapping("/boot-backup/copy")
    public ApiResponse copyBootVolumeBackup(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(ociBlockStorageService.copyBootVolumeBackup(
                    readLong(body, "tenantId"),
                    readStr(body, "backupId"),
                    readStr(body, "destinationRegion"),
                    readStr(body, "displayName")
            ));
        } catch (Exception e) {
            log.warn("跨区复制引导卷快照失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "跨区复制引导卷快照失败"));
        }
    }

    private static Long readLong(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return null;
        String val = String.valueOf(body.get(key)).trim();
        if (val.isEmpty()) return null;
        try {
            return Long.valueOf(val);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须为数字");
        }
    }

    private static String readStr(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return "";
        return String.valueOf(body.get(key)).trim();
    }

    private static boolean readBool(Map<String, Object> body, String key, boolean fallback) {
        if (body == null || body.get(key) == null) return fallback;
        return Boolean.parseBoolean(String.valueOf(body.get(key)));
    }

    private static String safeMessage(Exception e, String fallback) {
        return e.getMessage() != null && !e.getMessage().trim().isEmpty() ? e.getMessage() : fallback;
    }
}
