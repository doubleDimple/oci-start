package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

/**
 * upstream 内的一台后端（站点负载均衡与 Stream 共用）
 */
@Data
public class UpstreamServer {
    /** host:port（IPv4 / 域名 / [IPv6]:port） */
    private String address;
    private Integer weight;
    private Integer maxFails;
    /** 秒 */
    private Integer failTimeout;
    private boolean backup;
    private boolean down;
}
