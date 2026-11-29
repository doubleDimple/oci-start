package com.doubledimple.ociserver.pojo.request.nginx;

import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * Stream（TCP/UDP 转发）规则入参（契约 §9.4）
 */
@Data
public class StreamInput {
    private Long id;
    private String name;
    /** TCP / UDP / TCP_UDP */
    private String protocol;
    private Integer listenPort;
    private List<UpstreamServer> servers = new ArrayList<UpstreamServer>();
    /** ROUND_ROBIN / LEAST_CONN / IP_HASH */
    private String method;
    private Integer connectTimeout;
    private Integer proxyTimeout;
    private List<String> ipAllow = new ArrayList<String>();
    private List<String> ipDeny = new ArrayList<String>();
    private Boolean enabled;
    private String remark;
}
