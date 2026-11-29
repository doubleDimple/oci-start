package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class LoadBalance {
    private boolean enabled;
    /** ROUND_ROBIN / LEAST_CONN / IP_HASH */
    private String method;
    private List<UpstreamServer> servers = new ArrayList<UpstreamServer>();
    /** upstream keepalive 连接数，null = 不启用 */
    private Integer keepalive;
}
