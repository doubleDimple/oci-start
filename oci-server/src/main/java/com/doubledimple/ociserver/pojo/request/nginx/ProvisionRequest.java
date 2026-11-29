package com.doubledimple.ociserver.pojo.request.nginx;

import lombok.Data;

/**
 * CF 一键反代入参（契约 §5）
 */
@Data
public class ProvisionRequest {
    private String zoneId;
    private String zoneName;
    /** '' 或 '@' = 根域 */
    private String subdomain;
    private String targetUrl;
    private Dns dns = new Dns();
    private Https https = new Https();
    private boolean websocket;
    private boolean cfRealIp;

    @Data
    public static class Dns {
        private boolean enabled;
        private String ip;
        private boolean proxied;
    }

    @Data
    public static class Https {
        private boolean enabled;
        /** AUTO / LETS_ENCRYPT / CF_ORIGIN / EXISTING */
        private String provider;
        private Long certificateId;
        private boolean wildcard;
        private boolean forceHttps;
        private boolean fixSslMode;
    }
}
