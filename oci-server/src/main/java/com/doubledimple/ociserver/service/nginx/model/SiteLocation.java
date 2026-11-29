package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

@Data
public class SiteLocation {
    private String path;
    private String targetUrl;
    private boolean websocket;
    /** null = $host */
    private String hostHeader;
}
