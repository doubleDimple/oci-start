package com.doubledimple.dao.entity;

import lombok.Data;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.PrePersist;
import javax.persistence.PreUpdate;
import javax.persistence.Table;
import java.time.LocalDateTime;

/**
 * Nginx Stream（TCP/UDP 端口转发）规则
 */
@Data
@Entity
@Table(name = "nginx_stream")
public class NginxStream {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "name", length = 100)
    private String name;

    /** TCP / UDP / TCP_UDP */
    @Column(name = "protocol", length = 10)
    private String protocol;

    @Column(name = "listen_port")
    private Integer listenPort;

    /** JSON 数组：UpstreamServer */
    @Column(name = "servers", columnDefinition = "TEXT")
    private String servers;

    /** ROUND_ROBIN / LEAST_CONN / IP_HASH */
    @Column(name = "method", length = 20)
    private String method;

    @Column(name = "connect_timeout")
    private Integer connectTimeout;

    @Column(name = "proxy_timeout")
    private Integer proxyTimeout;

    /** JSON 数组 */
    @Column(name = "ip_allow", columnDefinition = "TEXT")
    private String ipAllow;

    /** JSON 数组 */
    @Column(name = "ip_deny", columnDefinition = "TEXT")
    private String ipDeny;

    @Column(name = "enabled")
    private Boolean enabled;

    /** APPLIED / PENDING / ERROR / DISABLED */
    @Column(name = "status", length = 20)
    private String status;

    @Column(name = "remark", length = 255)
    private String remark;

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
}
