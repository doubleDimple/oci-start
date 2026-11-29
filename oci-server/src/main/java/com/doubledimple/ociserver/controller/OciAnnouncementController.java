package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.service.oracle.OciAnnouncementService;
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
 * OCI 官方公告管理接口（列表、详情、已读确认与订阅清单）。
 */
@Slf4j
@RestController
@RequestMapping("/api/announcements")
public class OciAnnouncementController extends BaseController {

    @Resource
    private OciAnnouncementService ociAnnouncementService;

    @GetMapping("/list")
    public ApiResponse listAnnouncements(
            @RequestParam Long tenantId,
            @RequestParam(required = false) String announcementType,
            @RequestParam(required = false) String lifecycleState,
            @RequestParam(required = false) Boolean isBanner,
            @RequestParam(required = false) String search) {
        try {
            Map<String, Object> data = ociAnnouncementService.listAnnouncements(
                    tenantId, announcementType, lifecycleState, isBanner, search);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.warn("查询公告列表失败 tenantId={}: {}", tenantId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "查询公告列表失败");
        }
    }

    @GetMapping("/detail")
    public ApiResponse getAnnouncementDetail(
            @RequestParam Long tenantId,
            @RequestParam String announcementId) {
        try {
            Map<String, Object> data = ociAnnouncementService.getAnnouncementDetail(tenantId, announcementId);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.warn("查询公告详情失败 tenantId={} id={}: {}", tenantId, announcementId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "查询公告详情失败");
        }
    }

    @PostMapping("/acknowledge")
    public ApiResponse acknowledgeAnnouncement(@RequestBody Map<String, Object> body) {
        Long tenantId = null;
        String announcementId = null;
        if (body != null) {
            Object tid = body.get("tenantId");
            if (tid != null) {
                try {
                    tenantId = Long.valueOf(String.valueOf(tid).trim());
                } catch (NumberFormatException ignored) {
                    tenantId = null;
                }
            }
            Object aid = body.get("announcementId");
            if (aid != null) {
                announcementId = String.valueOf(aid).trim();
            }
        }
        try {
            Map<String, Object> data = ociAnnouncementService.acknowledgeAnnouncement(tenantId, announcementId);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.warn("标记公告已读失败 tenantId={} id={}: {}", tenantId, announcementId, e.getMessage());
            return ApiResponse.error(e.getMessage() != null ? e.getMessage() : "标记公告已读失败");
        }
    }
}
