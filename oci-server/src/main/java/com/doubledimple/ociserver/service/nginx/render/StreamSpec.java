package com.doubledimple.ociserver.service.nginx.render;

import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class StreamSpec {
    public static final String TCP = "TCP";
    public static final String UDP = "UDP";
    public static final String TCP_UDP = "TCP_UDP";

    private long id;
    private String protocol = TCP;
    private int listenPort;
    private List<UpstreamServer> servers = new ArrayList<UpstreamServer>();
    private String method = "ROUND_ROBIN";
    private int connectTimeout = 10;
    private int proxyTimeout = 600;
    private List<String> ipAllow = new ArrayList<String>();
    private List<String> ipDeny = new ArrayList<String>();
    private boolean enabled = true;
}
