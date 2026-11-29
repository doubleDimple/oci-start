package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.ociserver.pojo.request.nginx.SiteInput;
import com.doubledimple.ociserver.service.nginx.model.SiteView;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * Nginx 站点管理服务（契约 §3 + §9.1–§9.3）
 */
public interface ProxyConfigService {

    List<SiteView> listSites();

    SiteView getSite(Long id);

    SiteView createSite(SiteInput input);

    SiteView updateSite(Long id, SiteInput input);

    void deleteSite(Long id);

    SiteView toggleSite(Long id, boolean enabled);

    Map<String, Object> probeSite(Long id);

    Map<String, Object> previewSite(SiteInput input);

    Map<String, Object> tailSiteLogs(Long id, String type, int lines);

    Map<String, Object> uploadStaticZip(Long id, MultipartFile file);

    /**
     * 供 Cloudflare 一键反代写入或更新站点（不立即 reload，由流水线 reload 步骤统一生效）
     */
    UpsertSiteResult upsertProvisionedSite(String domain, String targetUrl, boolean websocket, boolean cfRealIp,
                                           boolean httpsEnabled, Long certificateId, boolean forceHttps,
                                           boolean cfProxied, String cfZoneId);

    /**
     * 当证书状态变化时同步引用该证书的站点的 sslStatus
     */
    void syncProxySslStatusByCertificate(Long sslCertificateId);

    class UpsertSiteResult {
        private final Long siteId;
        private final boolean updatedExisting;

        public UpsertSiteResult(Long siteId, boolean updatedExisting) {
            this.siteId = siteId;
            this.updatedExisting = updatedExisting;
        }

        public Long getSiteId() {
            return siteId;
        }

        public boolean isUpdatedExisting() {
            return updatedExisting;
        }
    }
}
