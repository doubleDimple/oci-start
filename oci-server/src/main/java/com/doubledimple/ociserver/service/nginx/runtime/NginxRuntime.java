package com.doubledimple.ociserver.service.nginx.runtime;

import com.doubledimple.ociserver.service.nginx.task.NginxTask;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Nginx 运行时抽象：HOST（宿主机直接管理）与 DOCKER（伴生容器 oci-start-nginx）
 */
public interface NginxRuntime {

    String mode();

    /** nginx 视角下的托管根目录（HOST = managedDir 绝对路径；DOCKER = /etc/nginx/oci） */
    String nginxRoot(Path managedDir);

    RuntimeStatus inspect(Path managedDir);

    /**
     * 安装并初始化 Nginx（在 INSTALL 异步任务中运行）。
     * beforeStart 回调在 configure 阶段渲染并写入初始配置文件。
     */
    void install(Path managedDir, NginxTask task, Runnable prepareFiles) throws Exception;

    RuntimeActionResult test(Path managedDir);

    RuntimeActionResult reload(Path managedDir);

    RuntimeActionResult start(Path managedDir);

    RuntimeActionResult stop(Path managedDir);

    RuntimeActionResult restart(Path managedDir);

    /** HOST 模式下确保主配置包含 oci-http.conf（及按需包含 oci-stream.conf） */
    IncludeBackup ensureIncludes(Path managedDir, boolean needStream) throws IOException;

    void revertIncludes(IncludeBackup backup);

    /** 尝试为宿主机安装 stream 动态模块（仅 HOST 动态模块未加载时生效） */
    boolean ensureStreamModule(Consumer<String> log);
}
