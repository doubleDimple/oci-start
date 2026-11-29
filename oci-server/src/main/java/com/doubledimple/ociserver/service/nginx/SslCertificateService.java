package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.SslCertificate;
import com.doubledimple.ociserver.pojo.request.nginx.AcmeSettingsRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateIssueRequest;
import com.doubledimple.ociserver.pojo.request.nginx.CertificateUploadRequest;
import com.doubledimple.ociserver.service.nginx.model.CertificateView;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;

import java.util.List;
import java.util.Map;

/**
 * SSL 证书服务接口（契约 §4）
 */
public interface SslCertificateService {

    List<CertificateView> listCertificates();

    CertificateView getCertificate(Long id);

    /**
     * 发起异步证书申请（LE / CF_ORIGIN），返回 {certificate, taskId}
     */
    Map<String, Object> issueCertificate(CertificateIssueRequest req);

    /**
     * 上传用户 PEM 证书与私钥
     */
    CertificateView uploadCertificate(CertificateUploadRequest req);

    /**
     * 手动续期 Let's Encrypt 证书，返回 {taskId}
     */
    Map<String, Object> renewCertificate(Long certificateId);

    void toggleAutoRenew(Long certificateId, boolean enabled);

    void deleteCertificate(Long certificateId);

    Map<String, Object> downloadCertificate(Long certificateId) throws Exception;

    List<CertificateView> matchCertificates(String domain);

    Map<String, Object> getAcmeSettings();

    Map<String, Object> updateAcmeSettings(AcmeSettingsRequest req);

    /**
     * 定时任务自动续期（剩余 <30 天、仅 Let's Encrypt），供 SslCertJob 调用
     */
    void processAutoRenewal();

    /**
     * 供 Cloudflare 一键反代在当前任务线程内同步执行证书申请，并将进度镜像到父任务指定步骤。
     */
    SslCertificate issueForProvision(CertificateIssueRequest req, NginxTask parentTask, String parentStepKey);
}
