package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.onesubscription.CommitmentClient;
import com.oracle.bmc.onesubscription.SubscribedServiceClient;
import com.oracle.bmc.onesubscription.SubscriptionClient;
import com.oracle.bmc.onesubscription.model.CommitmentSummary;
import com.oracle.bmc.onesubscription.model.SubscribedServiceSummary;
import com.oracle.bmc.onesubscription.model.SubscriptionSubscribedService;
import com.oracle.bmc.onesubscription.model.SubscriptionSummary;
import com.oracle.bmc.onesubscription.requests.ListCommitmentsRequest;
import com.oracle.bmc.onesubscription.requests.ListSubscribedServicesRequest;
import com.oracle.bmc.onesubscription.responses.ListCommitmentsResponse;
import com.oracle.bmc.onesubscription.responses.ListSubscribedServicesResponse;
import com.oracle.bmc.ospgateway.InvoiceServiceClient;
import com.oracle.bmc.ospgateway.SubscriptionServiceClient;
import com.oracle.bmc.ospgateway.model.Address;
import com.oracle.bmc.ospgateway.model.CreditCardPaymentDetail;
import com.oracle.bmc.ospgateway.model.CreditCardPaymentOption;
import com.oracle.bmc.ospgateway.model.Currency;
import com.oracle.bmc.ospgateway.model.InvoiceLineSummary;
import com.oracle.bmc.ospgateway.model.InvoiceSummary;
import com.oracle.bmc.ospgateway.model.OtherPaymentDetail;
import com.oracle.bmc.ospgateway.model.PaymentDetail;
import com.oracle.bmc.ospgateway.model.PaymentOption;
import com.oracle.bmc.ospgateway.model.PaypalPaymentDetail;
import com.oracle.bmc.ospgateway.model.PaypalPaymentOption;
import com.oracle.bmc.ospgateway.model.Subscription;
import com.oracle.bmc.ospgateway.requests.DownloadPdfContentRequest;
import com.oracle.bmc.ospgateway.requests.GetSubscriptionRequest;
import com.oracle.bmc.ospgateway.requests.ListInvoiceLinesRequest;
import com.oracle.bmc.ospgateway.requests.ListInvoicesRequest;
import com.oracle.bmc.ospgateway.requests.ListSubscriptionsRequest;
import com.oracle.bmc.ospgateway.responses.DownloadPdfContentResponse;
import com.oracle.bmc.ospgateway.responses.GetSubscriptionResponse;
import com.oracle.bmc.ospgateway.responses.ListInvoiceLinesResponse;
import com.oracle.bmc.ospgateway.responses.ListInvoicesResponse;
import com.oracle.bmc.ospgateway.responses.ListSubscriptionsResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * OCI 官方计费、付款方式、发票与赠金/承诺额度查询服务（基于 ospgateway + onesubscription SDK）。
 */
@Slf4j
@Service
public class OciBillingService {

    private static final int MAX_PDF_BYTES = 20 * 1024 * 1024;

    @Resource
    private TenantRepository tenantRepository;

    public static class InvoicePdfPayload {
        private final byte[] bytes;
        private final String contentType;
        private final String filename;

        public InvoicePdfPayload(byte[] bytes, String contentType, String filename) {
            this.bytes = bytes;
            this.contentType = contentType;
            this.filename = filename;
        }

        public byte[] getBytes() {
            return bytes;
        }

        public String getContentType() {
            return contentType;
        }

        public String getFilename() {
            return filename;
        }
    }

    /**
     * 查询租户的付款方式、计费订阅资料与发票历史清单。
     */
    public Map<String, Object> getPaymentsAndInvoices(Long tenantId, String statusFilter, String searchText) {
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            String homeRegion = resolveHomeRegion(tenant, provider);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("tenancyName", safeText(tenant.getTenancyName()));
            result.put("homeRegion", homeRegion);

            // 1. 订阅与付款方式（OSP Gateway SubscriptionServiceClient）
            String subscriptionWarning = null;
            Subscription ospSub = null;
            try {
                ospSub = fetchPrimaryOspSubscription(provider, compartmentId, homeRegion);
            } catch (Exception e) {
                subscriptionWarning = simplifyError(e);
                log.warn("读取 OSP 订阅与付款方式失败 tenantId={}: {}", tenantId, e.getMessage());
            }

            result.put("subscription", buildSubscriptionSummaryMap(ospSub));
            result.put("paymentOptions", buildPaymentOptions(ospSub));
            result.put("billingAddress", buildBillingAddress(ospSub == null ? null : ospSub.getBillingAddress()));
            if (subscriptionWarning != null) {
                result.put("subscriptionWarning", subscriptionWarning);
            }

            // 2. 发票列表（OSP Gateway InvoiceServiceClient）
            List<Map<String, Object>> invoices = new ArrayList<>();
            String invoicesWarning = null;
            BigDecimal totalAmount = BigDecimal.ZERO;
            BigDecimal totalDue = BigDecimal.ZERO;
            BigDecimal totalCredited = BigDecimal.ZERO;
            int openCount = 0;
            int pastDueCount = 0;
            int paidCount = 0;
            String currencyCode = ospSub != null && StringUtils.isNotBlank(ospSub.getCurrencyCode())
                    ? ospSub.getCurrencyCode() : "USD";
            String currencySymbol = "$";

            try (InvoiceServiceClient invoiceClient = InvoiceServiceClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider)) {
                invoiceClient.setRegion(homeRegion);
                ListInvoicesRequest.Status parsedStatus = parseInvoiceStatus(statusFilter);
                String trimmedSearch = StringUtils.isNotBlank(searchText) ? searchText.trim() : null;
                String nextPage = null;
                int fetchedPages = 0;
                final int maxPages = 10;

                do {
                    ListInvoicesRequest.Builder reqBuilder = ListInvoicesRequest.builder()
                            .compartmentId(compartmentId)
                            .ospHomeRegion(homeRegion)
                            .limit(100)
                            .sortBy(ListInvoicesRequest.SortBy.InvoiceDate)
                            .sortOrder(ListInvoicesRequest.SortOrder.Desc);
                    if (parsedStatus != null) {
                        reqBuilder.status(Collections.singletonList(parsedStatus));
                    }
                    if (trimmedSearch != null) {
                        reqBuilder.searchText(trimmedSearch);
                    }
                    if (StringUtils.isNotBlank(nextPage)) {
                        reqBuilder.page(nextPage);
                    }

                    ListInvoicesResponse resp = invoiceClient.listInvoices(reqBuilder.build());
                    List<InvoiceSummary> items = resp != null && resp.getInvoiceCollection() != null
                            && resp.getInvoiceCollection().getItems() != null
                            ? resp.getInvoiceCollection().getItems()
                            : Collections.<InvoiceSummary>emptyList();

                    for (InvoiceSummary inv : items) {
                        Map<String, Object> item = buildInvoiceMap(inv);
                        invoices.add(item);

                        if (inv.getInvoiceAmount() != null) {
                            totalAmount = totalAmount.add(inv.getInvoiceAmount());
                        }
                        if (inv.getInvoiceAmountDue() != null) {
                            totalDue = totalDue.add(inv.getInvoiceAmountDue());
                        }
                        if (inv.getInvoiceAmountCredited() != null) {
                            totalCredited = totalCredited.add(inv.getInvoiceAmountCredited());
                        }
                        if (inv.getCurrency() != null) {
                            if (StringUtils.isNotBlank(inv.getCurrency().getCurrencyCode())) {
                                currencyCode = inv.getCurrency().getCurrencyCode();
                            }
                            if (StringUtils.isNotBlank(inv.getCurrency().getCurrencySymbol())) {
                                currencySymbol = inv.getCurrency().getCurrencySymbol();
                            }
                        }

                        String st = inv.getInvoiceStatus() != null ? inv.getInvoiceStatus().getValue() : "";
                        if ("OPEN".equalsIgnoreCase(st)) {
                            openCount++;
                        } else if ("PAST_DUE".equalsIgnoreCase(st)) {
                            pastDueCount++;
                        } else if ("CLOSED".equalsIgnoreCase(st) || Boolean.TRUE.equals(inv.getIsPaid())) {
                            paidCount++;
                        }
                    }

                    String candidateNext = resp != null ? resp.getOpcNextPage() : null;
                    if (StringUtils.isBlank(candidateNext) || candidateNext.equals(nextPage) || items.isEmpty()) {
                        nextPage = null;
                    } else {
                        nextPage = candidateNext;
                    }
                    fetchedPages++;
                } while (nextPage != null && fetchedPages < maxPages);
            } catch (Exception e) {
                invoicesWarning = simplifyError(e);
                log.warn("读取 OSP 发票列表失败 tenantId={}: {}", tenantId, e.getMessage());
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalInvoices", invoices.size());
            summary.put("openCount", openCount);
            summary.put("pastDueCount", pastDueCount);
            summary.put("paidCount", paidCount);
            summary.put("totalAmount", totalAmount);
            summary.put("totalDue", totalDue);
            summary.put("totalCredited", totalCredited);
            summary.put("currencyCode", currencyCode);
            summary.put("currencySymbol", currencySymbol);

            result.put("summary", summary);
            result.put("invoices", invoices);
            if (invoicesWarning != null) {
                result.put("invoicesWarning", invoicesWarning);
            }
            return result;
        });
    }

    /**
     * 查询单张发票的逐项明细行。
     */
    public List<Map<String, Object>> listInvoiceLines(Long tenantId, String internalInvoiceId) {
        if (StringUtils.isBlank(internalInvoiceId)) {
            throw new IllegalArgumentException("发票内部 ID 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            String homeRegion = resolveHomeRegion(tenant, provider);

            List<Map<String, Object>> lines = new ArrayList<>();
            try (InvoiceServiceClient invoiceClient = InvoiceServiceClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider)) {
                invoiceClient.setRegion(homeRegion);
                ListInvoiceLinesRequest req = ListInvoiceLinesRequest.builder()
                        .compartmentId(compartmentId)
                        .ospHomeRegion(homeRegion)
                        .internalInvoiceId(internalInvoiceId.trim())
                        .limit(200)
                        .build();
                ListInvoiceLinesResponse resp = invoiceClient.listInvoiceLines(req);
                List<InvoiceLineSummary> items = resp != null && resp.getInvoiceLineCollection() != null
                        && resp.getInvoiceLineCollection().getItems() != null
                        ? resp.getInvoiceLineCollection().getItems()
                        : Collections.<InvoiceLineSummary>emptyList();

                for (InvoiceLineSummary line : items) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("product", safeText(line.getProduct()));
                    map.put("orderNo", safeText(line.getOrderNo()));
                    map.put("partNumber", safeText(line.getPartNumber()));
                    map.put("timeStart", formatDate(line.getTimeStart()));
                    map.put("timeEnd", formatDate(line.getTimeEnd()));
                    map.put("quantity", line.getQuantity());
                    map.put("netUnitPrice", line.getNetUnitPrice());
                    map.put("totalPrice", line.getTotalPrice());
                    Currency cur = line.getCurrency();
                    map.put("currencyCode", cur != null ? safeText(cur.getCurrencyCode()) : "USD");
                    map.put("currencySymbol", cur != null ? safeText(cur.getCurrencySymbol()) : "$");
                    lines.add(map);
                }
            }
            return lines;
        });
    }

    /**
     * 下载官方发票 PDF 文件。
     */
    public InvoicePdfPayload downloadInvoicePdf(Long tenantId, String internalInvoiceId) {
        if (StringUtils.isBlank(internalInvoiceId)) {
            throw new IllegalArgumentException("发票内部 ID 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            String homeRegion = resolveHomeRegion(tenant, provider);

            try (InvoiceServiceClient invoiceClient = InvoiceServiceClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider)) {
                invoiceClient.setRegion(homeRegion);
                DownloadPdfContentRequest req = DownloadPdfContentRequest.builder()
                        .compartmentId(compartmentId)
                        .ospHomeRegion(homeRegion)
                        .internalInvoiceId(internalInvoiceId.trim())
                        .build();
                DownloadPdfContentResponse resp = invoiceClient.downloadPdfContent(req);
                if (resp == null || resp.getInputStream() == null) {
                    throw new IllegalStateException("云端未返回发票 PDF 内容");
                }
                byte[] bytes = readBounded(resp.getInputStream(), MAX_PDF_BYTES);
                String contentType = StringUtils.isNotBlank(resp.getContentType())
                        ? resp.getContentType() : "application/pdf";
                String safeId = internalInvoiceId.replaceAll("[^a-zA-Z0-9._-]", "_");
                String filename = "invoice-" + safeId + ".pdf";
                return new InvoicePdfPayload(bytes, contentType, filename);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("下载发票 PDF 失败: " + simplifyError(e), e);
            }
        });
    }

    /**
     * 查询租户的赠金（Promotional / Free Trial Credits）与订阅承诺额度（OneSubscription + OSP Gateway）。
     */
    public Map<String, Object> getMyCredits(Long tenantId) {
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            String homeRegion = resolveHomeRegion(tenant, provider);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("tenancyName", safeText(tenant.getTenancyName()));
            result.put("homeRegion", homeRegion);

            // 1. OSP 订阅基础信息（展示账号计划类型与币种）
            Subscription ospSub = null;
            try {
                ospSub = fetchPrimaryOspSubscription(provider, compartmentId, homeRegion);
            } catch (Exception e) {
                log.debug("读取 OSP 订阅概览跳过 tenantId={}: {}", tenantId, e.getMessage());
            }
            result.put("subscription", buildSubscriptionSummaryMap(ospSub));

            // 2. OneSubscription 订阅、赠金与承诺池
            List<Map<String, Object>> creditItems = new ArrayList<>();
            String creditsWarning = null;
            BigDecimal totalGranted = BigDecimal.ZERO;
            BigDecimal totalUsed = BigDecimal.ZERO;
            BigDecimal totalAvailable = BigDecimal.ZERO;
            int activeCount = 0;
            int promoCount = 0;
            Date nearestExpire = null;
            Date now = new Date();
            String currencyCode = ospSub != null && StringUtils.isNotBlank(ospSub.getCurrencyCode())
                    ? ospSub.getCurrencyCode() : "USD";

            try (SubscriptionClient subClient = SubscriptionClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider);
                 SubscribedServiceClient subscribedServiceClient = SubscribedServiceClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider);
                 CommitmentClient commitmentClient = CommitmentClient.builder()
                    .clientConfigurator(ProxyContext.get())
                    .build(provider)) {

                subClient.setRegion(homeRegion);
                subscribedServiceClient.setRegion(homeRegion);
                commitmentClient.setRegion(homeRegion);

                List<SubscriptionSummary> subs = Collections.emptyList();
                Exception lastSubError = null;
                String planNumber = ospSub != null ? safeText(ospSub.getSubscriptionPlanNumber()) : "";
                String ospSubId = ospSub != null ? safeText(ospSub.getId()) : "";

                // Strategy A: 按 OSP 订阅计划编号（planNumber）查询 OneSubscription（官方推荐主参）
                if (StringUtils.isNotBlank(planNumber)) {
                    try {
                        com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest req =
                                com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest.builder()
                                        .compartmentId(compartmentId)
                                        .planNumber(planNumber)
                                        .isCommitInfoRequired(Boolean.TRUE)
                                        .limit(100)
                                        .build();
                        com.oracle.bmc.onesubscription.responses.ListSubscriptionsResponse resp =
                                subClient.listSubscriptions(req);
                        if (resp != null && resp.getItems() != null && !resp.getItems().isEmpty()) {
                            subs = resp.getItems();
                        }
                    } catch (Exception e) {
                        lastSubError = e;
                        log.debug("OneSubscription 按 planNumber 查询跳过 tenantId={} plan={}: {}", tenantId, planNumber, e.getMessage());
                    }
                }

                // Strategy B: 按 OSP subscriptionId 查询 OneSubscription
                if (subs.isEmpty() && StringUtils.isNotBlank(ospSubId)) {
                    try {
                        com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest req =
                                com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest.builder()
                                        .compartmentId(compartmentId)
                                        .subscriptionId(ospSubId)
                                        .isCommitInfoRequired(Boolean.TRUE)
                                        .limit(100)
                                        .build();
                        com.oracle.bmc.onesubscription.responses.ListSubscriptionsResponse resp =
                                subClient.listSubscriptions(req);
                        if (resp != null && resp.getItems() != null && !resp.getItems().isEmpty()) {
                            subs = resp.getItems();
                            lastSubError = null;
                        }
                    } catch (Exception e) {
                        lastSubError = e;
                        log.debug("OneSubscription 按 subscriptionId 查询跳过 tenantId={} subId={}: {}", tenantId, ospSubId, e.getMessage());
                    }
                }

                // Strategy C: 若无 OSP 订阅信息，再尝试按 compartmentId 直接查询
                if (subs.isEmpty() && StringUtils.isBlank(planNumber) && StringUtils.isBlank(ospSubId)) {
                    try {
                        com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest req =
                                com.oracle.bmc.onesubscription.requests.ListSubscriptionsRequest.builder()
                                        .compartmentId(compartmentId)
                                        .isCommitInfoRequired(Boolean.TRUE)
                                        .limit(100)
                                        .build();
                        com.oracle.bmc.onesubscription.responses.ListSubscriptionsResponse resp =
                                subClient.listSubscriptions(req);
                        if (resp != null && resp.getItems() != null && !resp.getItems().isEmpty()) {
                            subs = resp.getItems();
                            lastSubError = null;
                        }
                    } catch (Exception e) {
                        lastSubError = e;
                    }
                }

                for (SubscriptionSummary sub : subs) {
                    String subCurrency = sub.getCurrency() != null && StringUtils.isNotBlank(sub.getCurrency().getIsoCode())
                            ? sub.getCurrency().getIsoCode() : currencyCode;
                    currencyCode = subCurrency;

                    List<SubscriptionSubscribedService> services = sub.getSubscribedServices();
                    if (services == null || services.isEmpty()) {
                        continue;
                    }
                    for (SubscriptionSubscribedService svc : services) {
                        BigDecimal promoAmt = parseDecimal(svc.getOriginalPromoAmount());
                        BigDecimal fundedAmt = parseDecimal(svc.getFundedAllocationValue());
                        BigDecimal totalVal = parseDecimal(svc.getTotalValue());
                        BigDecimal usedAmt = parseDecimal(svc.getUsedAmount());
                        BigDecimal availAmt = parseDecimal(svc.getAvailableAmount());

                        BigDecimal granted = promoAmt.compareTo(BigDecimal.ZERO) > 0 ? promoAmt
                                : (fundedAmt.compareTo(BigDecimal.ZERO) > 0 ? fundedAmt
                                : (totalVal.compareTo(BigDecimal.ZERO) > 0 ? totalVal : usedAmt.add(availAmt)));

                        boolean isPromo = promoAmt.compareTo(BigDecimal.ZERO) > 0
                                || StringUtils.isNotBlank(svc.getPromoType())
                                || (StringUtils.isNotBlank(svc.getProgramType())
                                    && svc.getProgramType().toUpperCase(Locale.ROOT).contains("PROMO"))
                                || (StringUtils.isNotBlank(sub.getServiceName())
                                    && sub.getServiceName().toUpperCase(Locale.ROOT).contains("TRIAL"));

                        String status = StringUtils.isNotBlank(svc.getStatus()) ? svc.getStatus() : safeText(sub.getStatus());
                        boolean isActive = "SUBSCRIBED".equalsIgnoreCase(status) || "ACTIVE".equalsIgnoreCase(status);
                        if (isActive) {
                            activeCount++;
                        }
                        if (isPromo) {
                            promoCount++;
                        }

                        totalGranted = totalGranted.add(granted);
                        totalUsed = totalUsed.add(usedAmt);
                        totalAvailable = totalAvailable.add(availAmt);

                        Date endDate = svc.getTimeEnd() != null ? svc.getTimeEnd() : sub.getTimeEnd();
                        if (endDate != null && endDate.after(now)) {
                            if (nearestExpire == null || endDate.before(nearestExpire)) {
                                nearestExpire = endDate;
                            }
                        }

                        List<Map<String, Object>> commitments = fetchCommitmentsSafe(
                                commitmentClient, compartmentId, svc.getId());

                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", safeText(svc.getId()));
                        item.put("serviceName", safeText(sub.getServiceName()));
                        item.put("productName", svc.getProduct() != null ? safeText(svc.getProduct().getName()) : safeText(sub.getServiceName()));
                        item.put("partNumber", svc.getProduct() != null ? safeText(svc.getProduct().getPartNumber()) : "");
                        item.put("status", status);
                        item.put("active", isActive);
                        item.put("promotional", isPromo);
                        item.put("promoType", safeText(svc.getPromoType()));
                        item.put("programType", safeText(svc.getProgramType()));
                        item.put("pricingModel", safeText(svc.getPricingModel()));
                        item.put("currencyCode", subCurrency);
                        item.put("originalPromoAmount", promoAmt);
                        item.put("fundedAllocationValue", fundedAmt);
                        item.put("totalValue", totalVal);
                        item.put("grantedAmount", granted);
                        item.put("usedAmount", usedAmt);
                        item.put("availableAmount", availAmt);
                        item.put("usagePercent", computeUsagePercent(usedAmt, granted));
                        item.put("timeStart", formatDate(svc.getTimeStart() != null ? svc.getTimeStart() : sub.getTimeStart()));
                        item.put("timeEnd", formatDate(endDate));
                        item.put("daysRemaining", computeDaysRemaining(endDate, now));
                        item.put("orderNumber", svc.getOrderNumber() != null ? String.valueOf(svc.getOrderNumber()) : "");
                        item.put("csi", svc.getCsi() != null ? String.valueOf(svc.getCsi()) : "");
                        item.put("dataCenterRegion", safeText(svc.getDataCenterRegion()));
                        item.put("commitments", commitments);
                        creditItems.add(item);
                    }
                }

                // Strategy D: 若 ListSubscriptions 未返回服务行但已有 OSP subscriptionId，降级查询 SubscribedServiceClient
                if (creditItems.isEmpty() && StringUtils.isNotBlank(ospSubId)) {
                    try {
                        ListSubscribedServicesResponse svcResp = subscribedServiceClient.listSubscribedServices(
                                ListSubscribedServicesRequest.builder()
                                        .compartmentId(compartmentId)
                                        .subscriptionId(ospSubId)
                                        .limit(100)
                                        .build());
                        List<SubscribedServiceSummary> directServices = svcResp != null && svcResp.getItems() != null
                                ? svcResp.getItems() : Collections.<SubscribedServiceSummary>emptyList();
                        if (!directServices.isEmpty()) {
                            lastSubError = null;
                        }
                        for (SubscribedServiceSummary svc : directServices) {
                            BigDecimal promoAmt = parseDecimal(svc.getOriginalPromoAmount());
                            BigDecimal fundedAmt = parseDecimal(svc.getFundedAllocationValue());
                            BigDecimal totalVal = parseDecimal(svc.getTotalValue());
                            BigDecimal usedAmt = parseDecimal(svc.getUsedAmount());
                            BigDecimal availAmt = parseDecimal(svc.getAvailableAmount());

                            BigDecimal granted = promoAmt.compareTo(BigDecimal.ZERO) > 0 ? promoAmt
                                    : (fundedAmt.compareTo(BigDecimal.ZERO) > 0 ? fundedAmt
                                    : (totalVal.compareTo(BigDecimal.ZERO) > 0 ? totalVal : usedAmt.add(availAmt)));

                            boolean isPromo = promoAmt.compareTo(BigDecimal.ZERO) > 0
                                    || StringUtils.isNotBlank(svc.getPromoType())
                                    || (StringUtils.isNotBlank(svc.getProgramType())
                                        && svc.getProgramType().toUpperCase(Locale.ROOT).contains("PROMO"));

                            String status = safeText(svc.getStatus());
                            boolean isActive = "SUBSCRIBED".equalsIgnoreCase(status) || "ACTIVE".equalsIgnoreCase(status);
                            if (isActive) {
                                activeCount++;
                            }
                            if (isPromo) {
                                promoCount++;
                            }

                            totalGranted = totalGranted.add(granted);
                            totalUsed = totalUsed.add(usedAmt);
                            totalAvailable = totalAvailable.add(availAmt);

                            Date endDate = svc.getTimeEnd();
                            if (endDate != null && endDate.after(now)) {
                                if (nearestExpire == null || endDate.before(nearestExpire)) {
                                    nearestExpire = endDate;
                                }
                            }

                            List<Map<String, Object>> commitments = fetchCommitmentsSafe(
                                    commitmentClient, compartmentId, svc.getId());

                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("id", safeText(svc.getId()));
                            item.put("serviceName", svc.getProduct() != null ? safeText(svc.getProduct().getName()) : "");
                            item.put("productName", svc.getProduct() != null ? safeText(svc.getProduct().getName()) : "");
                            item.put("partNumber", svc.getProduct() != null ? safeText(svc.getProduct().getPartNumber()) : "");
                            item.put("status", status);
                            item.put("active", isActive);
                            item.put("promotional", isPromo);
                            item.put("promoType", safeText(svc.getPromoType()));
                            item.put("programType", safeText(svc.getProgramType()));
                            item.put("pricingModel", safeText(svc.getPricingModel()));
                            item.put("currencyCode", currencyCode);
                            item.put("originalPromoAmount", promoAmt);
                            item.put("fundedAllocationValue", fundedAmt);
                            item.put("totalValue", totalVal);
                            item.put("grantedAmount", granted);
                            item.put("usedAmount", usedAmt);
                            item.put("availableAmount", availAmt);
                            item.put("usagePercent", computeUsagePercent(usedAmt, granted));
                            item.put("timeStart", formatDate(svc.getTimeStart()));
                            item.put("timeEnd", formatDate(endDate));
                            item.put("daysRemaining", computeDaysRemaining(endDate, now));
                            item.put("orderNumber", svc.getOrderNumber() != null ? String.valueOf(svc.getOrderNumber()) : "");
                            item.put("csi", svc.getCsi() != null ? String.valueOf(svc.getCsi()) : "");
                            item.put("dataCenterRegion", safeText(svc.getDataCenterRegion()));
                            item.put("commitments", commitments);
                            creditItems.add(item);
                        }
                    } catch (Exception e) {
                        if (lastSubError == null) {
                            lastSubError = e;
                        }
                        log.debug("OneSubscription SubscribedService 查询跳过 tenantId={} subId={}: {}", tenantId, ospSubId, e.getMessage());
                    }
                }

                // 自助 PAYG / Free Tier 账号在无企业承诺合同时，OneSubscription 返回 404 NotAuthorizedOrNotFound 属正常云端行为
                if (creditItems.isEmpty() && lastSubError != null) {
                    if (isNotFoundOrUnauthorized(lastSubError)) {
                        if (ospSub == null) {
                            creditsWarning = "当前租户未开通 OneSubscription 赠金查询接口，或 API 密钥缺少订阅读取权限（404）。";
                        } else {
                            log.info("租户 {}（{}）在 OneSubscription 无活跃赠金/承诺池（404），按空余额展示",
                                    tenantId, safeText(ospSub.getPlanType() != null ? ospSub.getPlanType().getValue() : ""));
                        }
                    } else {
                        creditsWarning = simplifyError(lastSubError);
                        log.warn("读取 OneSubscription 赠金与额度失败 tenantId={}: {}", tenantId, lastSubError.getMessage());
                    }
                }
            } catch (Exception e) {
                if (!isNotFoundOrUnauthorized(e) || ospSub == null) {
                    creditsWarning = isNotFoundOrUnauthorized(e)
                            ? "当前租户未开通 OneSubscription 赠金查询接口，或 API 密钥缺少订阅读取权限（404）。"
                            : simplifyError(e);
                    log.warn("读取 OneSubscription 赠金与额度失败 tenantId={}: {}", tenantId, e.getMessage());
                }
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("currencyCode", currencyCode);
            summary.put("totalGranted", totalGranted);
            summary.put("totalUsed", totalUsed);
            summary.put("totalAvailable", totalAvailable);
            summary.put("usagePercent", computeUsagePercent(totalUsed, totalGranted));
            summary.put("activeCount", activeCount);
            summary.put("promoCount", promoCount);
            summary.put("totalPools", creditItems.size());
            summary.put("nearestExpireAt", formatDate(nearestExpire));
            summary.put("nearestExpireDays", computeDaysRemaining(nearestExpire, now));

            result.put("summary", summary);
            result.put("credits", creditItems);
            if (creditsWarning != null) {
                result.put("creditsWarning", creditsWarning);
            }
            return result;
        });
    }

    private Tenant loadOciTenant(Long tenantId) {
        if (tenantId == null || tenantId <= 0) {
            throw new IllegalArgumentException("无效的租户 ID");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("未找到对应租户"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("仅 OCI 租户支持付款、发票与赠金查询");
        }
        return tenant;
    }

    private String resolveHomeRegion(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        try {
            List<RegionSubscription> regions = OciUtils.queryRegions(provider);
            if (regions != null) {
                for (RegionSubscription rs : regions) {
                    if (Boolean.TRUE.equals(rs.getIsHomeRegion()) && StringUtils.isNotBlank(rs.getRegionName())) {
                        return rs.getRegionName();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查询主区域回退本地字段 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        if (StringUtils.isNotBlank(tenant.getRegionEn())) {
            return tenant.getRegionEn().trim();
        }
        String code = RegionEnum.getCodeByName(tenant.getRegion());
        if (StringUtils.isNotBlank(code)) {
            return code;
        }
        if (StringUtils.isNotBlank(tenant.getRegion())) {
            return tenant.getRegion().trim();
        }
        return "us-ashburn-1";
    }

    private Subscription fetchPrimaryOspSubscription(
            SimpleAuthenticationDetailsProvider provider,
            String compartmentId,
            String homeRegion) {
        try (SubscriptionServiceClient client = SubscriptionServiceClient.builder()
                .clientConfigurator(ProxyContext.get())
                .build(provider)) {
            client.setRegion(homeRegion);
            ListSubscriptionsResponse listResp = client.listSubscriptions(
                    ListSubscriptionsRequest.builder()
                            .compartmentId(compartmentId)
                            .ospHomeRegion(homeRegion)
                            .build());
            if (listResp == null || listResp.getSubscriptionCollection() == null
                    || listResp.getSubscriptionCollection().getItems() == null
                    || listResp.getSubscriptionCollection().getItems().isEmpty()) {
                return null;
            }
            List<com.oracle.bmc.ospgateway.model.SubscriptionSummary> items =
                    listResp.getSubscriptionCollection().getItems();
            com.oracle.bmc.ospgateway.model.SubscriptionSummary picked = items.get(0);
            for (com.oracle.bmc.ospgateway.model.SubscriptionSummary candidate : items) {
                String plan = candidate.getPlanType() != null ? candidate.getPlanType().getValue() : "";
                String state = candidate.getUpgradeState() != null ? candidate.getUpgradeState().getValue() : "";
                if ("UPGRADED".equalsIgnoreCase(state)
                        || "PAYG".equalsIgnoreCase(plan)
                        || "COMMITMENT".equalsIgnoreCase(plan)) {
                    picked = candidate;
                    break;
                }
            }
            String subId = picked.getId();
            GetSubscriptionResponse getResp = client.getSubscription(
                    GetSubscriptionRequest.builder()
                            .subscriptionId(subId)
                            .compartmentId(compartmentId)
                            .ospHomeRegion(homeRegion)
                            .build());
            return getResp == null ? null : getResp.getSubscription();
        }
    }

    private boolean isNotFoundOrUnauthorized(Throwable err) {
        Throwable cur = err;
        while (cur != null) {
            if (cur instanceof BmcException) {
                BmcException bmc = (BmcException) cur;
                if (bmc.getStatusCode() == 404
                        || "NotAuthorizedOrNotFound".equalsIgnoreCase(bmc.getServiceCode())) {
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("404") || msg.contains("NotAuthorizedOrNotFound"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private List<Map<String, Object>> fetchCommitmentsSafe(
            CommitmentClient commitmentClient,
            String compartmentId,
            String subscribedServiceId) {
        if (StringUtils.isBlank(subscribedServiceId)) {
            return Collections.emptyList();
        }
        try {
            ListCommitmentsResponse resp = commitmentClient.listCommitments(
                    ListCommitmentsRequest.builder()
                            .compartmentId(compartmentId)
                            .subscribedServiceId(subscribedServiceId)
                            .limit(50)
                            .build());
            List<CommitmentSummary> items = resp != null && resp.getItems() != null
                    ? resp.getItems() : Collections.<CommitmentSummary>emptyList();
            List<Map<String, Object>> list = new ArrayList<>();
            for (CommitmentSummary c : items) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", safeText(c.getId()));
                m.put("timeStart", formatDate(c.getTimeStart()));
                m.put("timeEnd", formatDate(c.getTimeEnd()));
                m.put("quantity", safeText(c.getQuantity()));
                m.put("fundedAllocationValue", parseDecimal(c.getFundedAllocationValue()));
                m.put("usedAmount", parseDecimal(c.getUsedAmount()));
                m.put("availableAmount", parseDecimal(c.getAvailableAmount()));
                list.add(m);
            }
            return list;
        } catch (Exception e) {
            log.debug("读取 Commitment 明细跳过 subscribedServiceId={}: {}", subscribedServiceId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> buildSubscriptionSummaryMap(Subscription sub) {
        if (sub == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", safeText(sub.getId()));
        map.put("subscriptionPlanNumber", safeText(sub.getSubscriptionPlanNumber()));
        map.put("planType", sub.getPlanType() != null ? sub.getPlanType().getValue() : "");
        map.put("accountType", sub.getAccountType() != null ? sub.getAccountType().getValue() : "");
        map.put("upgradeState", sub.getUpgradeState() != null ? sub.getUpgradeState().getValue() : "");
        map.put("upgradeStateDetails", sub.getUpgradeStateDetails() != null ? sub.getUpgradeStateDetails().getValue() : "");
        map.put("currencyCode", safeText(sub.getCurrencyCode()));
        map.put("isIntentToPay", Boolean.TRUE.equals(sub.getIsIntentToPay()));
        map.put("timeStart", formatDate(sub.getTimeStart()));
        map.put("timePlanUpgrade", formatDate(sub.getTimePlanUpgrade()));
        map.put("organizationId", safeText(sub.getOrganizationId()));
        return map;
    }

    private List<Map<String, Object>> buildPaymentOptions(Subscription sub) {
        if (sub == null || sub.getPaymentOptions() == null || sub.getPaymentOptions().isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (PaymentOption opt : sub.getPaymentOptions()) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (opt instanceof CreditCardPaymentOption) {
                CreditCardPaymentOption cc = (CreditCardPaymentOption) opt;
                m.put("type", "CREDIT_CARD");
                m.put("cardType", cc.getCreditCardType() != null ? cc.getCreditCardType().getValue() : "CARD");
                m.put("lastDigits", safeText(cc.getLastDigits()));
                m.put("nameOnCard", safeText(cc.getNameOnCard()));
                m.put("timeExpiration", formatDate(cc.getTimeExpiration()));
            } else if (opt instanceof PaypalPaymentOption) {
                PaypalPaymentOption pp = (PaypalPaymentOption) opt;
                m.put("type", "PAYPAL");
                m.put("emailAddress", safeText(pp.getEmailAddress()));
                String holder = (safeText(pp.getFirstName()) + " " + safeText(pp.getLastName())).trim();
                m.put("nameOnCard", holder);
                m.put("billingAgreementId", safeText(pp.getExtBillingAgreementId()));
            } else {
                m.put("type", "OTHER");
                m.put("cardType", opt.getClass().getSimpleName());
            }
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> buildBillingAddress(Address addr) {
        if (addr == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("companyName", safeText(addr.getCompanyName()));
        String fullName = (safeText(addr.getFirstName()) + " " + safeText(addr.getLastName())).trim();
        map.put("contactName", fullName);
        map.put("emailAddress", safeText(addr.getEmailAddress()));
        map.put("country", safeText(addr.getCountry()));
        map.put("state", StringUtils.isNotBlank(addr.getState()) ? addr.getState() : safeText(addr.getProvince()));
        map.put("city", safeText(addr.getCity()));
        map.put("line1", safeText(addr.getLine1()));
        map.put("postalCode", safeText(addr.getPostalCode()));
        return map;
    }

    private Map<String, Object> buildInvoiceMap(InvoiceSummary inv) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("invoiceId", safeText(inv.getInvoiceId()));
        map.put("invoiceNumber", safeText(inv.getInvoiceNumber()));
        map.put("internalInvoiceId", safeText(inv.getInternalInvoiceId()));
        map.put("invoiceStatus", inv.getInvoiceStatus() != null ? inv.getInvoiceStatus().getValue() : "");
        map.put("invoiceType", inv.getInvoiceType() != null ? inv.getInvoiceType().getValue() : "");
        map.put("isPaid", Boolean.TRUE.equals(inv.getIsPaid()));
        map.put("isPayable", Boolean.TRUE.equals(inv.getIsPayable()));
        map.put("isPaymentFailed", Boolean.TRUE.equals(inv.getIsPaymentFailed()));
        map.put("isDisplayDownloadPdf", Boolean.TRUE.equals(inv.getIsDisplayDownloadPdf()));
        map.put("invoiceAmount", inv.getInvoiceAmount() != null ? inv.getInvoiceAmount() : BigDecimal.ZERO);
        map.put("invoiceAmountDue", inv.getInvoiceAmountDue() != null ? inv.getInvoiceAmountDue() : BigDecimal.ZERO);
        map.put("invoiceAmountCredited", inv.getInvoiceAmountCredited() != null ? inv.getInvoiceAmountCredited() : BigDecimal.ZERO);
        map.put("invoiceAmountAdjusted", inv.getInvoiceAmountAdjusted() != null ? inv.getInvoiceAmountAdjusted() : BigDecimal.ZERO);
        map.put("invoiceAmountApplied", inv.getInvoiceAmountApplied() != null ? inv.getInvoiceAmountApplied() : BigDecimal.ZERO);
        Currency cur = inv.getCurrency();
        map.put("currencyCode", cur != null && StringUtils.isNotBlank(cur.getCurrencyCode()) ? cur.getCurrencyCode() : "USD");
        map.put("currencySymbol", cur != null && StringUtils.isNotBlank(cur.getCurrencySymbol()) ? cur.getCurrencySymbol() : "$");
        map.put("timeInvoice", formatDate(inv.getTimeInvoice()));
        map.put("timeInvoiceDue", formatDate(inv.getTimeInvoiceDue()));
        map.put("invoiceRefNumber", safeText(inv.getInvoiceRefNumber()));
        map.put("invoicePoNumber", safeText(inv.getInvoicePoNumber()));
        map.put("partyName", safeText(inv.getPartyName()));
        map.put("lastPayment", buildPaymentDetail(inv.getLastPaymentDetail()));
        return map;
    }

    private Map<String, Object> buildPaymentDetail(PaymentDetail detail) {
        if (detail == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("timePaidOn", formatDate(detail.getTimePaidOn()));
        map.put("paidBy", safeText(detail.getPaidBy()));
        map.put("amountPaid", detail.getAmountPaid());
        if (detail instanceof CreditCardPaymentDetail) {
            CreditCardPaymentDetail cc = (CreditCardPaymentDetail) detail;
            map.put("method", "CREDIT_CARD");
            map.put("cardType", cc.getCreditCardType() != null ? cc.getCreditCardType().getValue() : "CARD");
            map.put("lastDigits", safeText(cc.getLastDigits()));
        } else if (detail instanceof PaypalPaymentDetail) {
            map.put("method", "PAYPAL");
        } else if (detail instanceof OtherPaymentDetail) {
            OtherPaymentDetail other = (OtherPaymentDetail) detail;
            map.put("method", "OTHER");
            map.put("cardType", other.getCreditCardType() != null ? other.getCreditCardType().getValue() : "");
            map.put("lastDigits", safeText(other.getLastDigits()));
        } else {
            map.put("method", "OTHER");
        }
        return map;
    }

    private ListInvoicesRequest.Status parseInvoiceStatus(String raw) {
        if (StringUtils.isBlank(raw) || "ALL".equalsIgnoreCase(raw)) {
            return null;
        }
        for (ListInvoicesRequest.Status status : ListInvoicesRequest.Status.values()) {
            if (status.getValue().equalsIgnoreCase(raw.trim()) || status.name().equalsIgnoreCase(raw.trim())) {
                return status;
            }
        }
        return null;
    }

    private BigDecimal parseDecimal(String raw) {
        if (StringUtils.isBlank(raw)) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private double computeUsagePercent(BigDecimal used, BigDecimal granted) {
        if (granted == null || granted.compareTo(BigDecimal.ZERO) <= 0 || used == null) {
            return 0.0;
        }
        BigDecimal pct = used.multiply(BigDecimal.valueOf(100))
                .divide(granted, 1, RoundingMode.HALF_UP);
        double val = pct.doubleValue();
        if (val < 0) return 0.0;
        return Math.min(100.0, val);
    }

    private Long computeDaysRemaining(Date endDate, Date now) {
        if (endDate == null) {
            return null;
        }
        long diffMs = endDate.getTime() - now.getTime();
        return diffMs / (1000L * 60L * 60L * 24L);
    }

    private String formatDate(Date date) {
        if (date == null) {
            return "";
        }
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(date);
    }

    private String safeText(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private String simplifyError(Exception e) {
        String msg = e.getMessage();
        if (StringUtils.isBlank(msg)) {
            return e.getClass().getSimpleName();
        }
        int idx = msg.indexOf(" (opc-request-id");
        if (idx > 0) {
            msg = msg.substring(0, idx);
        }
        return msg.length() > 220 ? msg.substring(0, 220) + "..." : msg;
    }

    private byte[] readBounded(InputStream in, int maxBytes) throws Exception {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IllegalStateException("发票 PDF 文件超出大小限制");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
