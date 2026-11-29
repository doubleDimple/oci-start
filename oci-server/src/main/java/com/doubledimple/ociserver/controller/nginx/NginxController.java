package com.doubledimple.ociserver.controller.nginx;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.context.UserContext;
import com.doubledimple.ociserver.controller.BaseController;
import com.doubledimple.ociserver.pojo.request.nginx.AcmeSettingsRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateIssueRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateUploadRequest;
import com.doubledimple.ociserver.pojo.request.nginx.ProvisionRequest;
import com.doubledimple.ociserver.pojo.request.nginx.SiteInput;
import com.doubledimple.ociserver.pojo.request.nginx.StreamInput;
import com.doubledimple.ociserver.service.VerifyService;
import com.doubledimple.ociserver.service.nginx.NginxApplyException;
import com.doubledimple.ociserver.service.nginx.NginxManager;
import com.doubledimple.ociserver.service.nginx.NginxProvisionService;
import com.doubledimple.ociserver.service.nginx.NginxStreamService;
import com.doubledimple.ociserver.service.nginx.ProxyConfigService;
import com.doubledimple.ociserver.service.nginx.SslCertificateService;
import com.doubledimple.ociserver.service.nginx.model.GlobalSettings;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import com.doubledimple.ociserver.service.nginx.task.NginxTaskRegistry;
import com.doubledimple.ociserver.service.security.ExportVerificationGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

/**
 * Nginx 管理 · SSL 证书 · Cloudflare 一键反代 · Stream 转发控制器（契约 §1–§6, §9）
 */
@Slf4j
@Controller
@RequestMapping("/ssl")
@RequiredArgsConstructor
public class NginxController extends BaseController {

    private final ProxyConfigService proxyConfigService;
    private final SslCertificateService sslCertificateService;
    private final NginxManager nginxManager;
    private final NginxStreamService nginxStreamService;
    private final NginxProvisionService nginxProvisionService;
    private final NginxTaskRegistry taskRegistry;

    @Resource
    private VerifyService verifyService;

    // =================== §1 异步任务 ===================

    @GetMapping("/tasks/{taskId}")
    @ResponseBody
    public ApiResponse getTask(@PathVariable String taskId) {
        NginxTask task = taskRegistry.get(taskId);
        if (task == null) {
            return ApiResponse.error("任务不存在或已过期");
        }
        return ApiResponse.success(task.toView());
    }

    // =================== §2 运行时 ===================

    @GetMapping("/runtime/status")
    @ResponseBody
    public ApiResponse runtimeStatus() {
        try {
            return ApiResponse.success(nginxManager.getRuntimeStatus());
        } catch (Exception e) {
            log.error("获取 Nginx 运行时状态失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/runtime/install")
    @ResponseBody
    public ApiResponse runtimeInstall() {
        try {
            String taskId = nginxManager.startInstall();
            return ApiResponse.success(Collections.singletonMap("taskId", taskId));
        } catch (Exception e) {
            log.error("启动 Nginx 安装任务失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/runtime/action/{action}")
    @ResponseBody
    public ApiResponse runtimeAction(@PathVariable String action) {
        try {
            return ApiResponse.success(nginxManager.executeAction(action));
        } catch (Exception e) {
            log.error("执行 Nginx 操作失败 action={}", action, e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/runtime/apply")
    @ResponseBody
    public ApiResponse runtimeApply() {
        try {
            return ApiResponse.success(nginxManager.applyExplicit("手动应用配置"));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.error("应用 Nginx 配置失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    // =================== §3 + §9.1 站点 ===================

    @GetMapping("/sites")
    @ResponseBody
    public ApiResponse listSites() {
        try {
            return ApiResponse.success(proxyConfigService.listSites());
        } catch (Exception e) {
            log.error("获取站点列表失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/sites/{id}")
    @ResponseBody
    public ApiResponse getSite(@PathVariable Long id) {
        try {
            return ApiResponse.success(proxyConfigService.getSite(id));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/sites")
    @ResponseBody
    public ApiResponse createSite(@RequestBody SiteInput input) {
        try {
            return ApiResponse.success(proxyConfigService.createSite(input));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("新建站点失败: {}", e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PutMapping("/sites/{id}")
    @ResponseBody
    public ApiResponse updateSite(@PathVariable Long id, @RequestBody SiteInput input) {
        try {
            return ApiResponse.success(proxyConfigService.updateSite(id, input));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("更新站点失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @DeleteMapping("/sites/{id}")
    @ResponseBody
    public ApiResponse deleteSite(@PathVariable Long id) {
        try {
            proxyConfigService.deleteSite(id);
            return ApiResponse.success("删除成功");
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("删除站点失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/sites/{id}/toggle")
    @ResponseBody
    public ApiResponse toggleSite(@PathVariable Long id, @RequestBody Map<String, Boolean> body) {
        try {
            boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
            return ApiResponse.success(proxyConfigService.toggleSite(id, enabled));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("切换站点状态失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/sites/{id}/probe")
    @ResponseBody
    public ApiResponse probeSite(@PathVariable Long id) {
        try {
            return ApiResponse.success(proxyConfigService.probeSite(id));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/sites/preview")
    @ResponseBody
    public ApiResponse previewSite(@RequestBody SiteInput input) {
        try {
            return ApiResponse.success(proxyConfigService.previewSite(input));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/sites/{id}/logs")
    @ResponseBody
    public ApiResponse siteLogs(@PathVariable Long id,
                                @RequestParam(defaultValue = "access") String type,
                                @RequestParam(defaultValue = "200") int lines) {
        try {
            return ApiResponse.success(proxyConfigService.tailSiteLogs(id, type, lines));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/sites/{id}/static-upload")
    @ResponseBody
    public ApiResponse uploadStaticZip(@PathVariable Long id, @RequestParam("file") MultipartFile file) {
        try {
            return ApiResponse.success(proxyConfigService.uploadStaticZip(id, file));
        } catch (Exception e) {
            log.warn("上传静态站点压缩包失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    // =================== §4 证书 ===================

    @GetMapping("/certificates")
    @ResponseBody
    public ApiResponse listCertificates() {
        try {
            return ApiResponse.success(sslCertificateService.listCertificates());
        } catch (Exception e) {
            log.error("获取证书列表失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/certificates/{id}")
    @ResponseBody
    public ApiResponse getCertificate(@PathVariable Long id) {
        try {
            return ApiResponse.success(sslCertificateService.getCertificate(id));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/certificates/issue")
    @ResponseBody
    public ApiResponse issueCertificate(@RequestBody CertificateIssueRequest req) {
        try {
            return ApiResponse.success(sslCertificateService.issueCertificate(req));
        } catch (Exception e) {
            log.warn("申请证书失败: {}", e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/certificates/upload")
    @ResponseBody
    public ApiResponse uploadCertificate(@RequestBody CertificateUploadRequest req) {
        try {
            return ApiResponse.success(sslCertificateService.uploadCertificate(req));
        } catch (Exception e) {
            log.warn("上传证书失败: {}", e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/certificates/{id}/renew")
    @ResponseBody
    public ApiResponse renewCertificate(@PathVariable Long id) {
        try {
            return ApiResponse.success(sslCertificateService.renewCertificate(id));
        } catch (Exception e) {
            log.warn("续期证书失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PutMapping("/certificates/{id}/auto-renew")
    @ResponseBody
    public ApiResponse toggleAutoRenew(@PathVariable Long id, @RequestBody Map<String, Boolean> body) {
        try {
            boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
            sslCertificateService.toggleAutoRenew(id, enabled);
            return ApiResponse.success("自动续期设置更新成功");
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @DeleteMapping("/certificates/{id}")
    @ResponseBody
    public ApiResponse deleteCertificate(@PathVariable Long id) {
        try {
            sslCertificateService.deleteCertificate(id);
            return ApiResponse.success("证书删除成功");
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/certificates/{id}/download")
    public ResponseEntity<byte[]> downloadCertificate(@PathVariable Long id, HttpServletRequest request) {
        try {
            verifyService.checkCodeForExport(UserContext.getUsername(), request.getHeader("X-Verify-Code"));
            Map<String, Object> result = sslCertificateService.downloadCertificate(id);

            byte[] content = (byte[]) result.get("content");
            String fileName = (String) result.get("fileName");

            HttpHeaders headers = new HttpHeaders();
            headers.setCacheControl("no-store");
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentDispositionFormData("attachment", fileName);
            headers.setContentLength(content.length);

            return ResponseEntity.ok().headers(headers).body(content);
        } catch (ExportVerificationGuard.ExportVerificationException e) {
            return ResponseEntity.status(403)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("证书下载失败，异常类型:{}", e.getClass().getSimpleName());
            return ResponseEntity.badRequest().header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
    }

    @GetMapping("/certificates/match")
    @ResponseBody
    public ApiResponse matchCertificates(@RequestParam String domain) {
        try {
            return ApiResponse.success(sslCertificateService.matchCertificates(domain));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/certificates/settings")
    @ResponseBody
    public ApiResponse getAcmeSettings() {
        try {
            return ApiResponse.success(sslCertificateService.getAcmeSettings());
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PutMapping("/certificates/settings")
    @ResponseBody
    public ApiResponse updateAcmeSettings(@RequestBody AcmeSettingsRequest req) {
        try {
            return ApiResponse.success(sslCertificateService.updateAcmeSettings(req));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    // =================== §5 Cloudflare 一键反代 ===================

    @GetMapping("/provision/context")
    @ResponseBody
    public ApiResponse provisionContext() {
        try {
            return ApiResponse.success(nginxProvisionService.getContext());
        } catch (Exception e) {
            log.error("获取一键反代上下文失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/provision")
    @ResponseBody
    public ApiResponse startProvision(@RequestBody ProvisionRequest req) {
        try {
            String taskId = nginxProvisionService.startProvision(req);
            return ApiResponse.success(Collections.singletonMap("taskId", taskId));
        } catch (Exception e) {
            log.warn("启动一键反代任务失败: {}", e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    // =================== §6 配置 / 历史 / 全局 / 日志 ===================

    @GetMapping("/config/files")
    @ResponseBody
    public ApiResponse configFiles() {
        try {
            return ApiResponse.success(nginxManager.getConfigFiles());
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/config/history")
    @ResponseBody
    public ApiResponse configHistory() {
        try {
            return ApiResponse.success(nginxManager.getConfigHistory());
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/config/history/{id}")
    @ResponseBody
    public ApiResponse configHistoryDetail(@PathVariable Long id) {
        try {
            return ApiResponse.success(nginxManager.getConfigHistoryDetail(id));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/config/global")
    @ResponseBody
    public ApiResponse getGlobalSettings() {
        try {
            return ApiResponse.success(nginxManager.getGlobalSettings());
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PutMapping("/config/global")
    @ResponseBody
    public ApiResponse updateGlobalSettings(@RequestBody GlobalSettings settings) {
        try {
            return ApiResponse.success(nginxManager.updateGlobalSettings(settings));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/config/global/refresh-cf-ips")
    @ResponseBody
    public ApiResponse refreshCfIps() {
        try {
            return ApiResponse.success(nginxManager.refreshCfIpRanges());
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/logs")
    @ResponseBody
    public ApiResponse globalLogs(@RequestParam(defaultValue = "access") String type,
                                  @RequestParam(defaultValue = "200") int lines) {
        try {
            return ApiResponse.success(nginxManager.tailGlobalLogs(type, lines));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    // =================== §9.4 Stream（TCP/UDP 端口转发） ===================

    @GetMapping("/streams")
    @ResponseBody
    public ApiResponse listStreams() {
        try {
            return ApiResponse.success(nginxStreamService.listStreams());
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/streams")
    @ResponseBody
    public ApiResponse createStream(@RequestBody StreamInput input) {
        try {
            return ApiResponse.success(nginxStreamService.createStream(input));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("新建 Stream 规则失败: {}", e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @PutMapping("/streams/{id}")
    @ResponseBody
    public ApiResponse updateStream(@PathVariable Long id, @RequestBody StreamInput input) {
        try {
            return ApiResponse.success(nginxStreamService.updateStream(id, input));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            log.warn("更新 Stream 规则失败 id={}: {}", id, e.getMessage());
            return ApiResponse.error(e.getMessage());
        }
    }

    @DeleteMapping("/streams/{id}")
    @ResponseBody
    public ApiResponse deleteStream(@PathVariable Long id) {
        try {
            nginxStreamService.deleteStream(id);
            return ApiResponse.success("删除成功");
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/streams/{id}/toggle")
    @ResponseBody
    public ApiResponse toggleStream(@PathVariable Long id, @RequestBody Map<String, Boolean> body) {
        try {
            boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
            return ApiResponse.success(nginxStreamService.toggleStream(id, enabled));
        } catch (NginxApplyException e) {
            return applyFailure(e);
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/streams/{id}/probe")
    @ResponseBody
    public ApiResponse probeStream(@PathVariable Long id) {
        try {
            return ApiResponse.success(nginxStreamService.probeStream(id));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    private ApiResponse applyFailure(NginxApplyException e) {
        return ApiResponse.builder()
                .success(false)
                .code(500)
                .message("Nginx 配置校验失败")
                .data(e.toData())
                .build();
    }
}
