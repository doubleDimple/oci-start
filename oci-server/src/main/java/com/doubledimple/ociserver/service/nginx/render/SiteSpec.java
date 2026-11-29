package com.doubledimple.ociserver.service.nginx.render;

import com.doubledimple.ociserver.service.nginx.model.LoadBalance;
import com.doubledimple.ociserver.service.nginx.model.SiteLocation;
import com.doubledimple.ociserver.service.nginx.model.StoredBasicAuth;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 渲染单个站点所需的全部已解析数据（与数据库实体解耦，便于单元测试）
 */
@Data
public class SiteSpec {
    public static final String PROXY = "PROXY";
    public static final String STATIC = "STATIC";
    public static final String REDIRECT = "REDIRECT";

    private long id;
    private String siteType = PROXY;
    private String domain;
    private List<String> aliases = new ArrayList<String>();
    private boolean enabled = true;

    private String targetUrl;
    private boolean websocket;
    private String hostHeader;
    private List<SiteLocation> locations = new ArrayList<SiteLocation>();
    private LoadBalance loadBalance;
    private Integer proxyTimeout;

    /** nginx 视角下的静态根目录 */
    private String staticRoot;
    private String staticIndex;
    private boolean spaFallback;

    private String redirectUrl;
    private int redirectCode = 301;
    private boolean redirectKeepPath;

    private boolean httpsEnabled;
    private Long certificateId;
    /** 证书文件已就绪（存在且未处于 PENDING/ERROR） */
    private boolean certReady;
    private boolean forceHttps;
    private boolean hsts;
    private boolean cfRealIp;
    private int listenPort = 80;
    private int httpsPort = 443;
    private String maxBodySize;
    private String extraConfig;

    private List<String> ipAllow = new ArrayList<String>();
    private List<String> ipDeny = new ArrayList<String>();
    private boolean basicAuthEnabled;
    private String basicAuthRealm;
    private List<StoredBasicAuth.User> authUsers = new ArrayList<StoredBasicAuth.User>();
}
