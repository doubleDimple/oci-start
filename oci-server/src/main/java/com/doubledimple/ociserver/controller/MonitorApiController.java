package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ocimonitor.service.MonitorDeployService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 监控探针管理接口（已移除未鉴权的匿名下载与匿名上报接口）。
 */
@RestController
@RequestMapping("/api/monitor")
@Slf4j
public class MonitorApiController extends BaseController {

    @Resource
    private MonitorDeployService monitorDeployService;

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
