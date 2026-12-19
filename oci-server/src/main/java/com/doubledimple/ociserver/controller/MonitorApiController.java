package com.doubledimple.ociserver.controller;

import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ocicommon.param.monitor.MonitorAlert;
import com.doubledimple.ocicommon.param.monitor.MonitorReportDTO;
import com.doubledimple.ocimonitor.service.MonitorCoreService;
import com.doubledimple.ocimonitor.service.MonitorDeployService;
import com.doubledimple.ocimonitor.service.quality.NetworkQualityService;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.config.socker.MonitorWebSocketHandler;
import com.doubledimple.ociserver.service.AlertService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.Optional;

/**
 * 管理端使用登录会话，探针上报仅接受与实例绑定的凭据。
 */
@RestController
@RequestMapping("/api/monitor")
@Slf4j
public class MonitorApiController extends BaseController {

    @Resource
    private MonitorDeployService monitorDeployService;

    @Resource
    private NetworkQualityService networkQualityService;

    @Resource
    private OracleInstanceDetailRepository instanceRepository;

    @Resource
    private MonitorCoreService monitorCoreService;

    @Resource
    private MonitorWebSocketHandler monitorWebSocketHandler;

    @Resource
    private AlertService alertService;

    @PostMapping("/report")
    @AuditLog(ignore = true)
    public ResponseEntity<Void> receiveReport(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody MonitorReportDTO report) {
        Optional<Long> localId = networkQualityService.verifyAgentInstanceId(authorization);
        if (!localId.isPresent()) {
            return ResponseEntity.status(401).build();
        }
        // 脚本的 token 是云实例 ID，不能仅凭它写入心跳或向前端广播。
        if (!StringUtils.hasText(report.getToken())
                || !report.getToken().equals(instanceRepository.findMonitorInstanceId(localId.get()))) {
            return ResponseEntity.status(403).build();
        }
        if (!validMetrics(report)) {
            return ResponseEntity.badRequest().build();
        }

        MonitorAlert alert = monitorCoreService.processReportData(localId.get(), report);
        monitorWebSocketHandler.broadcast(report);
        if (alert != null) {
            alertService.sendAlertAsync(alert);
        }
        return ResponseEntity.ok().build();
    }

    private static boolean validMetrics(MonitorReportDTO report) {
        MonitorReportDTO.CpuInfo cpu = report.getCpu();
        MonitorReportDTO.MemInfo memory = report.getMemory();
        return cpu != null && cpu.getUsage() != null && cpu.getUsage() >= 0 && cpu.getUsage() <= 100
                && memory != null && memory.getTotal() != null && memory.getTotal() > 0
                && memory.getUsed() != null && memory.getUsed() >= 0 && memory.getUsed() <= memory.getTotal();
    }

    /**
     * [管理端] 一键安装监控
     */
    @PostMapping("/install")
    public ApiResponse installAgent(@RequestParam String vpsId) {
        log.info("接收到安装请求, vpsId: {}", vpsId);
        try {
            return monitorDeployService.installAgent(vpsId);
        } catch (Exception e) {
            log.error("安装探针失败", e);
            return ApiResponse.error("安装失败: " + e.getMessage());
        }
    }

    /**
     * [管理端] 一键卸载监控
     */
    @PostMapping("/uninstall")
    public ApiResponse uninstallAgent(@RequestParam String vpsId) {
        try {
            String result = monitorDeployService.uninstallAgent(vpsId);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("卸载探针失败", e);
            return ApiResponse.error("卸载失败: " + e.getMessage());
        }
    }
}
