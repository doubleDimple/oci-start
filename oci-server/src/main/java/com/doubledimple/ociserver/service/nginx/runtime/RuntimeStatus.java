package com.doubledimple.ociserver.service.nginx.runtime;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * Nginx 运行时状态视图（对应契约 §2 + §9.4）
 */
@Data
public class RuntimeStatus {
    /** HOST / DOCKER */
    private String mode;
    private boolean installed;
    private boolean running;
    /** 纯版本号，例如 1.26.2 */
    private String version;
    /** nginx / openresty / null */
    private String flavor;
    /** HOST: 二进制路径；DOCKER: 镜像名 */
    private String binary;
    /** HOST: 主 nginx.conf；DOCKER: /etc/nginx/oci/nginx.conf */
    private String confPath;
    /** Java 侧 data/nginx 绝对路径 */
    private String managedDir;
    /** HOST: 主配置已含 oci include；DOCKER 恒 true */
    private boolean includeInstalled;
    private boolean canInstall;
    private boolean canManage;
    /**
     * null | NOT_ROOT | NOT_LINUX | NO_PACKAGE_MANAGER | DOCKER_CLI_MISSING
     * | DOCKER_DAEMON_UNREACHABLE | DATA_MOUNT_UNKNOWN | CONTAINER_EXITED | INCLUDE_MISSING
     */
    private String problem;
    private String problemDetail;
    private List<PortStatus> ports = new ArrayList<PortStatus>();

    private int sites;
    private int enabledSites;
    private int certificates;
    private int expiringCertificates;
    private boolean pendingChanges;
    private String lastApplyAt;
    private String lastApplyError;

    private boolean streamSupported;
    private String streamProblem;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PortStatus {
        private int port;
        private Boolean listening;
        private String process;
    }
}
