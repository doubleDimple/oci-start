package com.doubledimple.ociserver.pojo.request.nginx;

import com.doubledimple.ociserver.service.nginx.model.BasicAuth;
import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 站点保存 / 预览入参（契约 §3 + §9）。id 仅预览时使用。
 */
@Data
public class SiteInput {
    private Long id;
    /** PROXY / STATIC / REDIRECT */
    private String siteType;
    private String domain;
    private List<String> aliases = new ArrayList<String>();
    private String targetUrl;
    private boolean websocket;
    private String hostHeader;
    private List<SiteLocation> locations = new ArrayList<SiteLocation>();
    private LoadBalance loadBalance;
    private String staticRoot;
    private String staticIndex;
    private boolean spaFallback;
    private String redirectUrl;
    private Integer redirectCode;
    private boolean redirectKeepPath;
    private List<String> ipAllow = new ArrayList<String>();
    private List<String> ipDeny = new ArrayList<String>();
    private BasicAuth basicAuth;
    private boolean httpsEnabled;
    private Long certificateId;
    private boolean forceHttps;
    private boolean hsts;
    private boolean cfRealIp;
    private Integer listenPort;
    private Integer httpsPort;
    private String maxBodySize;
    private Integer proxyTimeout;
    private String extraConfig;
    private Boolean enabled;
    private String remark;
}
