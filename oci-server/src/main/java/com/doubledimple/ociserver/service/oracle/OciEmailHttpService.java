package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.email.Email;
import com.oracle.bmc.email.EmailClient;
import com.oracle.bmc.email.model.Configuration;
import com.oracle.bmc.email.model.SenderSummary;
import com.oracle.bmc.email.requests.GetEmailConfigurationRequest;
import com.oracle.bmc.email.requests.ListSendersRequest;
import com.oracle.bmc.email.responses.GetEmailConfigurationResponse;
import com.oracle.bmc.email.responses.ListSendersResponse;
import com.oracle.bmc.emaildataplane.EmailDP;
import com.oracle.bmc.emaildataplane.EmailDPClient;
import com.oracle.bmc.emaildataplane.model.EmailAddress;
import com.oracle.bmc.emaildataplane.model.EmailSubmittedResponse;
import com.oracle.bmc.emaildataplane.model.Recipients;
import com.oracle.bmc.emaildataplane.model.Sender;
import com.oracle.bmc.emaildataplane.model.SubmitEmailDetails;
import com.oracle.bmc.emaildataplane.requests.SubmitEmailRequest;
import com.oracle.bmc.emaildataplane.responses.SubmitEmailResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI Email Delivery HTTPS Submission (EmailDataPlane API) 免 SMTP 端口发信服务：
 * - 通过 HTTPS REST SubmitEmail 直接发信，绕过 25/587 SMTP 端口封禁
 * - 自动查询租户当前区域的 Approved Senders 与真实 HTTP Submit Endpoint（适配 cell0/cell1 等多单元）
 * - 返回 OCI MessageId、EnvelopeId 以及被抑制退信名单（Suppressed Recipients）
 */
@Slf4j
@Service
public class OciEmailHttpService {

    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Email> emailCpClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, EmailDP> emailDpClientFactory;

    @Autowired
    public OciEmailHttpService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> EmailClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> EmailDPClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciEmailHttpService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Email> emailCpClientFactory,
            Function<SimpleAuthenticationDetailsProvider, EmailDP> emailDpClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.emailCpClientFactory = emailCpClientFactory;
        this.emailDpClientFactory = emailDpClientFactory;
    }

    public Map<String, Object> listApprovedSenders(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        Email cpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            cpClient = emailCpClientFactory.apply(provider);

            List<String> warnings = new ArrayList<>();
            List<Map<String, Object>> senders = new ArrayList<>();
            int activeCount = 0;

            try {
                String page = null;
                int guard = 0;
                do {
                    ListSendersResponse resp = cpClient.listSenders(
                            ListSendersRequest.builder()
                                    .compartmentId(tenancyId)
                                    .limit(50)
                                    .page(page)
                                    .build());
                    if (resp != null && resp.getItems() != null) {
                        for (SenderSummary item : resp.getItems()) {
                            String state = item.getLifecycleState() != null
                                    ? item.getLifecycleState().getValue() : "UNKNOWN";
                            if ("DELETED".equalsIgnoreCase(state)) {
                                continue;
                            }
                            if ("ACTIVE".equalsIgnoreCase(state)) {
                                activeCount++;
                            }
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("id", item.getId());
                            row.put("emailAddress", item.getEmailAddress());
                            row.put("lifecycleState", state);
                            row.put("timeCreated", formatDate(item.getTimeCreated()));
                            senders.add(row);
                        }
                    }
                    page = resp != null ? resp.getOpcNextPage() : null;
                    guard++;
                } while (StringUtils.isNotBlank(page) && guard < 10);
            } catch (Exception e) {
                log.warn("查询 Approved Senders 失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("查询 Approved Senders 失败（仍可手动填写已批准发件人邮箱）：" + e.getMessage());
            }

            String httpSubmitEndpoint = null;
            String smtpSubmitEndpoint = null;
            try {
                GetEmailConfigurationResponse cfgResp = cpClient.getEmailConfiguration(
                        GetEmailConfigurationRequest.builder()
                                .compartmentId(tenancyId)
                                .build());
                Configuration cfg = cfgResp != null ? cfgResp.getConfiguration() : null;
                if (cfg != null) {
                    httpSubmitEndpoint = ensureHttpsEndpoint(cfg.getHttpSubmitEndpoint());
                    smtpSubmitEndpoint = StringUtils.trimToNull(cfg.getSmtpSubmitEndpoint());
                }
            } catch (Exception e) {
                log.debug("读取 Email Configuration 失败 tenantId={}: {}", tenantId, e.getMessage());
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("tenantName", tenant.getUserName());
            result.put("region", tenant.getRegion());
            result.put("totalSenders", senders.size());
            result.put("activeSenders", activeCount);
            result.put("senders", senders);
            result.put("httpSubmitEndpoint", httpSubmitEndpoint);
            result.put("smtpSubmitEndpoint", smtpSubmitEndpoint);
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(cpClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> submitEmail(
            Long tenantId,
            String fromEmail,
            String fromName,
            List<String> toEmails,
            List<String> ccEmails,
            List<String> bccEmails,
            String subject,
            String bodyText,
            String bodyHtml,
            String replyTo) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String trimmedFrom = requireValidEmail("发件人邮箱（Approved Sender）", fromEmail);
        List<EmailAddress> toList = parseEmailList("收件人（To）", toEmails);
        List<EmailAddress> ccList = parseEmailList("抄送（Cc）", ccEmails);
        List<EmailAddress> bccList = parseEmailList("密送（Bcc）", bccEmails);
        if (toList.isEmpty() && ccList.isEmpty() && bccList.isEmpty()) {
            throw new IllegalArgumentException("请至少填写一个收件人邮箱");
        }

        String trimmedSubject = StringUtils.trimToNull(subject);
        if (trimmedSubject == null) {
            throw new IllegalArgumentException("邮件主题不能为空");
        }
        String trimmedText = StringUtils.trimToNull(bodyText);
        String trimmedHtml = StringUtils.trimToNull(bodyHtml);
        if (trimmedText == null && trimmedHtml == null) {
            throw new IllegalArgumentException("纯文本正文或 HTML 正文至少填写一项");
        }

        List<EmailAddress> replyToList = null;
        if (StringUtils.isNotBlank(replyTo)) {
            String validReplyTo = requireValidEmail("回复邮箱（Reply-To）", replyTo);
            replyToList = Collections.singletonList(EmailAddress.builder().email(validReplyTo).build());
        }

        TenantProxyBinder.applyForTenant(tenant);
        Email cpClient = null;
        EmailDP dpClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            cpClient = emailCpClientFactory.apply(provider);
            dpClient = emailDpClientFactory.apply(provider);

            String resolvedEndpoint = resolveHttpSubmitEndpoint(cpClient, tenancyId);
            if (StringUtils.isNotBlank(resolvedEndpoint)) {
                dpClient.setEndpoint(resolvedEndpoint);
            }

            EmailAddress.Builder fromBuilder = EmailAddress.builder().email(trimmedFrom);
            if (StringUtils.isNotBlank(fromName)) {
                fromBuilder.name(fromName.trim());
            }
            Sender sender = Sender.builder()
                    .compartmentId(tenancyId)
                    .senderAddress(fromBuilder.build())
                    .build();

            Recipients.Builder recipientsBuilder = Recipients.builder();
            if (!toList.isEmpty()) {
                recipientsBuilder.to(toList);
            }
            if (!ccList.isEmpty()) {
                recipientsBuilder.cc(ccList);
            }
            if (!bccList.isEmpty()) {
                recipientsBuilder.bcc(bccList);
            }

            SubmitEmailDetails.Builder detailsBuilder = SubmitEmailDetails.builder()
                    .sender(sender)
                    .recipients(recipientsBuilder.build())
                    .subject(trimmedSubject);
            if (trimmedText != null) {
                detailsBuilder.bodyText(trimmedText);
            }
            if (trimmedHtml != null) {
                detailsBuilder.bodyHtml(trimmedHtml);
            }
            if (replyToList != null) {
                detailsBuilder.replyTo(replyToList);
            }

            SubmitEmailResponse resp = dpClient.submitEmail(
                    SubmitEmailRequest.builder()
                            .submitEmailDetails(detailsBuilder.build())
                            .build());
            EmailSubmittedResponse submitted = resp != null ? resp.getEmailSubmittedResponse() : null;

            List<String> suppressed = new ArrayList<>();
            if (submitted != null && submitted.getSuppressedRecipients() != null) {
                for (EmailAddress addr : submitted.getSuppressedRecipients()) {
                    if (addr != null && StringUtils.isNotBlank(addr.getEmail())) {
                        suppressed.add(addr.getEmail());
                    }
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("messageId", submitted != null ? submitted.getMessageId() : null);
            out.put("envelopeId", submitted != null ? submitted.getEnvelopeId() : null);
            out.put("opcRequestId", resp != null ? resp.getOpcRequestId() : null);
            out.put("suppressedRecipients", suppressed);
            out.put("httpSubmitEndpoint", StringUtils.defaultIfBlank(resolvedEndpoint, dpClient.getEndpoint()));
            out.put("recipientCount", toList.size() + ccList.size() + bccList.size());
            out.put("submittedAt", formatDate(new Date()));
            return out;
        } finally {
            closeQuietly(dpClient);
            closeQuietly(cpClient);
            TenantProxyBinder.clear();
        }
    }

    private String resolveHttpSubmitEndpoint(Email cpClient, String tenancyId) {
        if (cpClient == null) {
            return null;
        }
        try {
            GetEmailConfigurationResponse cfgResp = cpClient.getEmailConfiguration(
                    GetEmailConfigurationRequest.builder()
                            .compartmentId(tenancyId)
                            .build());
            Configuration cfg = cfgResp != null ? cfgResp.getConfiguration() : null;
            if (cfg != null && StringUtils.isNotBlank(cfg.getHttpSubmitEndpoint())) {
                return ensureHttpsEndpoint(cfg.getHttpSubmitEndpoint());
            }
        } catch (Exception e) {
            log.debug("自动获取 Email HTTP Submit Endpoint 失败，将回退至 SDK 默认区域端点: {}", e.getMessage());
        }
        return null;
    }

    static String ensureHttpsEndpoint(String raw) {
        String trimmed = StringUtils.trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return trimmed;
        }
        return "https://" + trimmed;
    }

    private static String requireValidEmail(String label, String email) {
        String trimmed = StringUtils.trimToNull(email);
        if (trimmed == null || !SIMPLE_EMAIL.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(label + "格式不正确");
        }
        return trimmed;
    }

    private static List<EmailAddress> parseEmailList(String label, List<String> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String item : rawList) {
            if (item == null) continue;
            for (String part : item.split("[,;\\s\\n\\r]+")) {
                String trimmed = StringUtils.trimToNull(part);
                if (trimmed != null) {
                    if (!SIMPLE_EMAIL.matcher(trimmed).matches()) {
                        throw new IllegalArgumentException(label + "包含无效邮箱地址：" + trimmed);
                    }
                    dedup.add(trimmed);
                }
            }
        }
        List<EmailAddress> out = new ArrayList<>();
        for (String addr : dedup) {
            out.add(EmailAddress.builder().email(addr).build());
        }
        return out;
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) {
            throw new IllegalArgumentException("请先选择 OCI 租户");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("租户不存在: " + tenantId));
        OciPermissions.require(tenant, permission);
        return tenant;
    }

    private static String requireTenancyId(Tenant tenant) {
        String tenancyId = StringUtils.trimToNull(tenant.getTenancy());
        if (tenancyId == null) {
            throw new IllegalStateException("租户未配置 Tenancy OCID");
        }
        return tenancyId;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static String formatDate(Date date) {
        if (date == null) return null;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(date);
    }
}
