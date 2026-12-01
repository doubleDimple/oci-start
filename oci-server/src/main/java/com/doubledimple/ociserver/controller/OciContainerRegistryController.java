package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.service.oracle.OciContainerRegistryService;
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
 * OCI 容器镜像仓库 (OCIR) 管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/oci/container-registry")
@AuditLog(title = "容器镜像仓库")
public class OciContainerRegistryController extends BaseController {

    @Resource
    private OciContainerRegistryService containerRegistryService;

    @GetMapping("/overview")
    public ApiResponse getOverview(@RequestParam Long tenantId) {
        try {
            return ApiResponse.success(containerRegistryService.getOverview(tenantId));
        } catch (Exception e) {
            log.warn("查询容器镜像仓库总览失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询容器镜像仓库总览失败"));
        }
    }

    @GetMapping("/images")
    public ApiResponse listImages(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String repositoryId,
            @RequestParam(required = false) String repositoryName,
            @RequestParam(required = false) String namespace) {
        try {
            return ApiResponse.success(containerRegistryService.listImages(tenantId, repositoryId, repositoryName, namespace));
        } catch (Exception e) {
            log.warn("查询容器镜像列表失败 tenantId={}, repo={}: {}", tenantId, repositoryId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询容器镜像列表失败"));
        }
    }

    @GetMapping("/image/detail")
    public ApiResponse getImageDetail(@RequestParam Long tenantId, @RequestParam String imageId) {
        try {
            return ApiResponse.success(containerRegistryService.getImageDetail(tenantId, imageId));
        } catch (Exception e) {
            log.warn("查询容器镜像详情失败 tenantId={}, imageId={}: {}", tenantId, imageId, e.getMessage());
            return ApiResponse.error(safeMessage(e, "查询容器镜像详情失败"));
        }
    }

    @PostMapping("/repository/create")
    public ApiResponse createRepository(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(containerRegistryService.createRepository(
                    readLong(body, "tenantId"),
                    readStr(body, "displayName"),
                    readBool(body, "isPublic"),
                    readBool(body, "isImmutable"),
                    readStr(body, "readmeContent")
            ));
        } catch (Exception e) {
            log.warn("创建容器镜像仓库失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "创建容器镜像仓库失败"));
        }
    }

    @PostMapping("/repository/update")
    public ApiResponse updateRepository(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(containerRegistryService.updateRepository(
                    readLong(body, "tenantId"),
                    readStr(body, "repositoryId"),
                    readBool(body, "isPublic"),
                    readBool(body, "isImmutable"),
                    readStr(body, "readmeContent")
            ));
        } catch (Exception e) {
            log.warn("更新容器镜像仓库失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新容器镜像仓库失败"));
        }
    }

    @PostMapping("/repository/delete")
    public ApiResponse deleteRepository(@RequestBody Map<String, Object> body) {
        try {
            containerRegistryService.deleteRepository(readLong(body, "tenantId"), readStr(body, "repositoryId"));
            return ApiResponse.success("已删除容器镜像仓库");
        } catch (Exception e) {
            log.warn("删除容器镜像仓库失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除容器镜像仓库失败"));
        }
    }

    @PostMapping("/image/delete")
    public ApiResponse deleteImage(@RequestBody Map<String, Object> body) {
        try {
            containerRegistryService.deleteImage(readLong(body, "tenantId"), readStr(body, "imageId"));
            return ApiResponse.success("已删除容器镜像");
        } catch (Exception e) {
            log.warn("删除容器镜像失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "删除容器镜像失败"));
        }
    }

    @PostMapping("/config/update")
    public ApiResponse updateConfiguration(@RequestBody Map<String, Object> body) {
        try {
            return ApiResponse.success(containerRegistryService.updateConfiguration(
                    readLong(body, "tenantId"),
                    readBool(body, "isRepositoryCreatedOnFirstPush")
            ));
        } catch (Exception e) {
            log.warn("更新容器仓库全局配置失败: {}", e.getMessage());
            return ApiResponse.error(safeMessage(e, "更新容器仓库全局配置失败"));
        }
    }

    private static Long readLong(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).longValue();
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }

    private static String readStr(Map<String, Object> body, String key) {
        if (body == null) return null;
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static Boolean readBool(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return null;
        Object value = body.get(key);
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static String safeMessage(Exception e, String fallback) {
        if (e == null || e.getMessage() == null || e.getMessage().trim().isEmpty()) {
            return fallback;
        }
        String msg = e.getMessage();
        if (msg.contains("FREE_TIER_NOT_SUPPORTED") || msg.contains("Free tier account is not supported")) {
            return "当前账号为免费账号 (Free Tier)，云端容器镜像仓库 (OCIR) 仅对升级按量付费 (PAYG) 的账号开放";
        }
        return msg;
    }
}
