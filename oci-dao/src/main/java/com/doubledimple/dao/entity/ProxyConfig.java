package com.doubledimple.dao.entity;

import lombok.Data;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.PrePersist;
import javax.persistence.PreUpdate;
import javax.persistence.Table;
import java.time.LocalDateTime;

/**
* @Description:  反向代理配置
* @Param:
* @return:
* @Author: doubleDimple
* @Date: 11/1/25 1:36 PM
*/
@Data
@Entity
@Table(name = "proxy_config")
public class ProxyConfig {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "domain", nullable = false, unique = true)
    private String domain;

    @Column(name = "target_host", nullable = false)
    private String targetHost;

    @Column(name = "target_port", nullable = false)
    private Integer targetPort;

    @Column(name = "protocol")
    private String protocol = "http";

    @Column(name = "enable_ssl")
    private Boolean enableSsl = false;

    @Column(name = "enable_websocket")
    private Boolean enableWebSocket = false;

    @Column(name = "ssl_certificate_id")
    private Long sslCertificateId;

    @Column(name = "config_status")
    @Enumerated(EnumType.STRING)
    private ConfigStatus configStatus = ConfigStatus.PENDING;

    @Column(name = "ssl_status")
    @Enumerated(EnumType.STRING)
    private SslStatus sslStatus = SslStatus.NOT_CONFIGURED;

    // 新增字段
    @Column(name = "custom_config", columnDefinition = "TEXT")
    private String customConfig;

    @Column(name = "remark")
    private String remark;

    @Column(name = "load_balance_type")
    private String loadBalanceType;

    @Column(name = "enable_health_check")
    private Boolean enableHealthCheck = false;

    @Column(name = "health_check_path")
    private String healthCheckPath;

    @Column(name = "health_check_interval")
    private Integer healthCheckInterval;

    @Column(name = "enable_rate_limit")
    private Boolean enableRateLimit = false;

    @Column(name = "rate_limit")
    private Integer rateLimit;

    @Column(name = "enable_cache")
    private Boolean enableCache = false;

    @Column(name = "cache_time")
    private Integer cacheTime;

    // ===== Nginx 站点管理（2026-11）新增列：全部可空，读取时 null 取默认值 =====

    /** PROXY / STATIC / REDIRECT，null 按 PROXY */
    @Column(name = "site_type", length = 20)
    private String siteType;

    /** JSON 数组：额外 server_name */
    @Column(name = "aliases", columnDefinition = "TEXT")
    private String aliases;

    @Column(name = "target_url", length = 1000)
    private String targetUrl;

    @Column(name = "host_header", length = 255)
    private String hostHeader;

    /** JSON 数组：附加 location */
    @Column(name = "locations", columnDefinition = "TEXT")
    private String locations;

    /** JSON：负载均衡配置 */
    @Column(name = "load_balance", columnDefinition = "TEXT")
    private String loadBalance;

    @Column(name = "static_root", length = 500)
    private String staticRoot;

    @Column(name = "static_index", length = 255)
    private String staticIndex;

    @Column(name = "spa_fallback")
    private Boolean spaFallback;

    @Column(name = "redirect_url", length = 1000)
    private String redirectUrl;

    @Column(name = "redirect_code")
    private Integer redirectCode;

    @Column(name = "redirect_keep_path")
    private Boolean redirectKeepPath;

    @Column(name = "force_https")
    private Boolean forceHttps;

    @Column(name = "hsts")
    private Boolean hsts;

    @Column(name = "cf_real_ip")
    private Boolean cfRealIp;

    @Column(name = "listen_port")
    private Integer listenPort;

    @Column(name = "https_port")
    private Integer httpsPort;

    @Column(name = "max_body_size", length = 20)
    private String maxBodySize;

    @Column(name = "proxy_timeout")
    private Integer proxyTimeout;

    @Column(name = "extra_config", columnDefinition = "TEXT")
    private String extraConfig;

    /** JSON 数组：IP / CIDR 白名单 */
    @Column(name = "ip_allow", columnDefinition = "TEXT")
    private String ipAllow;

    /** JSON 数组：IP / CIDR 黑名单 */
    @Column(name = "ip_deny", columnDefinition = "TEXT")
    private String ipDeny;

    /** JSON：{enabled, realm, users:[{username, hash}]}，hash 为 {SSHA}，不存明文 */
    @Column(name = "basic_auth", columnDefinition = "TEXT")
    private String basicAuth;

    @Column(name = "cf_managed")
    private Boolean cfManaged;

    @Column(name = "cf_proxied")
    private Boolean cfProxied;

    @Column(name = "cf_zone_id", length = 64)
    private String cfZoneId;

    @Column(name = "create_time")
    private LocalDateTime createTime;

    @Column(name = "update_time")
    private LocalDateTime updateTime;

    @PrePersist
    protected void onCreate() {
        createTime = LocalDateTime.now();
        updateTime = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updateTime = LocalDateTime.now();
    }

    public enum ConfigStatus {
        PENDING, APPLIED, ERROR, DISABLED
    }

    public enum SslStatus {
        NOT_CONFIGURED, CONFIGURED, PENDING, ERROR
    }
}
