package com.doubledimple.ociserver.service.nginx.render;

import com.doubledimple.ociserver.service.nginx.model.GlobalSettings;
import lombok.Data;

/**
 * 渲染上下文：运行模式、nginx 视角下的托管目录、nginx 版本与全局设置
 */
@Data
public class RenderContext {
    public static final String HOST = "HOST";
    public static final String DOCKER = "DOCKER";

    private String mode = HOST;
    /** nginx 看到的托管目录（HOST: data/nginx 绝对路径；DOCKER: /etc/nginx/oci），不带结尾斜杠 */
    private String root;
    /** nginx 看到的 Basic Auth htpasswd 目录（HOST 可指向 /var/www/oci-start/.auth 以避免 /root 权限拒绝）；空则默认 root/auth */
    private String authRoot;
    /** 纯版本号，可为 null */
    private String version;
    private GlobalSettings global = new GlobalSettings();
    /** DOCKER 主配置是否 include oci-stream.conf */
    private boolean includeStream = true;

    public boolean isDocker() {
        return DOCKER.equals(mode);
    }

    public String effectiveAuthRoot() {
        if (authRoot != null && !authRoot.trim().isEmpty()) {
            String r = authRoot.trim();
            while (r.length() > 1 && r.endsWith("/")) {
                r = r.substring(0, r.length() - 1);
            }
            return r;
        }
        String base = root == null ? "" : root.trim();
        while (base.length() > 1 && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/auth";
    }
}
