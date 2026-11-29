package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class GlobalSettings {
    private boolean gzip = true;
    private String maxBodySize = "50m";
    private boolean serverTokens = false;
    /** 只读：用于 cfRealIp 的 Cloudflare 官方 IP 段 */
    private List<String> cfIpRanges = new ArrayList<String>();
    /** 只读 */
    private String cfIpUpdatedAt;
    /** 全局 IP 黑名单 */
    private List<String> ipDeny = new ArrayList<String>();
}
