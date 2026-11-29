package com.doubledimple.ociserver.service.nginx.runtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * 自动识别运行模式：容器内 -> DOCKER；宿主机 -> HOST。
 */
@Component
public class NginxRuntimeResolver {

    private final NginxRuntime runtime;

    public NginxRuntimeResolver(
            @Value("${oci.nginx.docker-image:nginx:stable-alpine}") String dockerImage,
            @Value("${oci.nginx.mode:}") String explicitMode) {
        boolean docker;
        if ("DOCKER".equalsIgnoreCase(explicitMode)) {
            docker = true;
        } else if ("HOST".equalsIgnoreCase(explicitMode)) {
            docker = false;
        } else {
            docker = detectDockerEnvironment();
        }
        this.runtime = docker ? new DockerNginxRuntime(dockerImage) : new HostNginxRuntime();
    }

    public NginxRuntime getRuntime() {
        return runtime;
    }

    public static boolean detectDockerEnvironment() {
        if (new File("/.dockerenv").exists()) {
            return true;
        }
        Path cgroup = Paths.get("/proc/1/cgroup");
        if (Files.isReadable(cgroup)) {
            try {
                String content = new String(Files.readAllBytes(cgroup), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                return content.contains("docker") || content.contains("kubepods") || content.contains("containerd");
            } catch (Exception ignore) {
                return false;
            }
        }
        return false;
    }
}
