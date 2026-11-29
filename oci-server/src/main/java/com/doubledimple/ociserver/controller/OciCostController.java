package com.doubledimple.ociserver.controller;

import com.doubledimple.ociserver.pojo.request.CostQueryRequest;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.service.CloudBusinessService;
import com.doubledimple.ociserver.service.oracle.OciBillingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.annotation.Resource;
import java.util.List;
import java.util.Map;

/**
 * @version 1.0.0
 * @ClassName OciCostController
 * @Description OCI 费用、付款与发票、我的赠金查询接口
 * @Author renyx
 * @Date 2025-11-30 10:33
 */
@Controller
@RequestMapping("/cost")
@Slf4j
public class OciCostController extends BaseController{

    @Resource
    CloudBusinessService cloudBusinessService;

    @Resource
    OciBillingService ociBillingService;

    //查询账号的花费
    @PostMapping("/query")
    @ResponseBody
    public ApiResponse queryCost(@RequestBody CostQueryRequest costQueryRequest){
        return cloudBusinessService.queryDailyCost(costQueryRequest);
    }

    /**
     * 查询租户付款方式、计费资料与发票列表（OSP Gateway）。
     */
    @GetMapping("/billing/invoices")
    @ResponseBody
    public ApiResponse getPaymentsAndInvoices(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String search) {
        try {
            Map<String, Object> data = ociBillingService.getPaymentsAndInvoices(tenantId, status, search);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.warn("查询付款与发票失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "查询付款与发票失败");
        }
    }

    /**
     * 查询单张发票明细行。
     */
    @GetMapping("/billing/invoice-lines")
    @ResponseBody
    public ApiResponse getInvoiceLines(
            @RequestParam Long tenantId,
            @RequestParam String internalInvoiceId) {
        try {
            List<Map<String, Object>> lines = ociBillingService.listInvoiceLines(tenantId, internalInvoiceId);
            return ApiResponse.success(lines);
        } catch (Exception e) {
            log.warn("查询发票明细失败 tenantId={} invoice={}: {}", tenantId, internalInvoiceId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "查询发票明细失败");
        }
    }

    /**
     * 下载官方发票 PDF。
     */
    @GetMapping("/billing/invoice-pdf")
    public ResponseEntity<byte[]> downloadInvoicePdf(
            @RequestParam Long tenantId,
            @RequestParam String internalInvoiceId) {
        OciBillingService.InvoicePdfPayload payload = ociBillingService.downloadInvoicePdf(tenantId, internalInvoiceId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + payload.getFilename() + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType(payload.getContentType()))
                .contentLength(payload.getBytes().length)
                .body(payload.getBytes());
    }

    /**
     * 查询租户的赠金余额与订阅承诺额度（OneSubscription + OSP Gateway）。
     */
    @GetMapping("/billing/credits")
    @ResponseBody
    public ApiResponse getMyCredits(@RequestParam Long tenantId) {
        try {
            Map<String, Object> data = ociBillingService.getMyCredits(tenantId);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.warn("查询我的赠金失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "查询我的赠金失败");
        }
    }
}
