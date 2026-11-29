package com.doubledimple.ociserver.service.nginx.runtime;

import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Docker 伴生容器 Nginx 运行时：经 docker CLI 管理 oci-start-nginx（host 网络，挂载共享配置卷）。
 */
@Slf4j
public class DockerNginxRuntime implements NginxRuntime {

    public static final String CONTAINER_NAME = "oci-start-nginx";
    public static final String CONTAINER_ROOT = "/etc/nginx/oci";

    private static final Pattern CONTAINER_ID_PATTERN = Pattern.compile("/containers/([0-9a-f]{64})/");
    private static final Pattern VERSION_PATTERN = Pattern.compile("(?i)nginx/([0-9]+\\.[0-9]+\\.[0-9]+)");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String dockerImage;

    public DockerNginxRuntime(String dockerImage) {
        this.dockerImage = (dockerImage == null || dockerImage.trim().isEmpty())
                ? "nginx:stable-alpine" : dockerImage.trim();
    }

    @Override
    public String mode() {
        return RenderContext.DOCKER;
    }

    @Override
    public String nginxRoot(Path managedDir) {
        return CONTAINER_ROOT;
    }

    @Override
    public RuntimeStatus inspect(Path managedDir) {
        RuntimeStatus status = new RuntimeStatus();
        status.setMode(mode());
        status.setManagedDir(managedDir.toAbsolutePath().normalize().toString());
        status.setConfPath(CONTAINER_ROOT + "/nginx.conf");
        status.setIncludeInstalled(true);
        status.setStreamSupported(true);
        status.setStreamProblem(null);

        List<RuntimeStatus.PortStatus> ports = new ArrayList<RuntimeStatus.PortStatus>();
        ports.add(new RuntimeStatus.PortStatus(80, null, null));
        ports.add(new RuntimeStatus.PortStatus(443, null, null));
        status.setPorts(ports);

        CommandRunner.Result cli = CommandRunner.run(5, "docker", "--version");
        if (!cli.isSuccess()) {
            status.setCanInstall(false);
            status.setCanManage(false);
            status.setProblem("DOCKER_CLI_MISSING");
            status.setProblemDetail("容器内未安装 docker CLI，无法管理伴生 Nginx 容器");
            return status;
        }

        CommandRunner.Result daemon = CommandRunner.run(10, "docker", "version", "--format", "{{.Server.Version}}");
        if (!daemon.isSuccess()) {
            status.setCanInstall(false);
            status.setCanManage(false);
            status.setProblem("DOCKER_DAEMON_UNREACHABLE");
            status.setProblemDetail("无法连接 Docker Daemon，请确认容器已挂载 /var/run/docker.sock：" + daemon.getOutput());
            return status;
        }

        String hostNginxDir = resolveHostManagedDir(managedDir);
        if (hostNginxDir == null) {
            status.setCanInstall(false);
            status.setCanManage(false);
            status.setProblem("DATA_MOUNT_UNKNOWN");
            status.setProblemDetail("无法识别数据目录对应的宿主机路径，请确认宿主机已将数据目录挂载到当前容器");
            return status;
        }

        CommandRunner.Result insp = CommandRunner.run(10, "docker", "inspect",
                "--format", "{{.State.Running}}|{{.State.Status}}|{{.Config.Image}}", CONTAINER_NAME);
        if (!insp.isSuccess()) {
            status.setInstalled(false);
            status.setRunning(false);
            status.setBinary(dockerImage);
            status.setCanInstall(true);
            status.setCanManage(true);
            return status;
        }

        String[] parts = insp.getOutput().trim().split("\\|", -1);
        boolean running = parts.length > 0 && "true".equalsIgnoreCase(parts[0].trim());
        String state = parts.length > 1 ? parts[1].trim() : "unknown";
        String image = parts.length > 2 && !parts[2].trim().isEmpty() ? parts[2].trim() : dockerImage;

        status.setInstalled(true);
        status.setRunning(running);
        status.setBinary(image);
        status.setFlavor("nginx");
        status.setCanInstall(false);
        status.setCanManage(true);

        if (running) {
            CommandRunner.Result ver = CommandRunner.run(10, "docker", "exec", CONTAINER_NAME, "nginx", "-v");
            Matcher m = VERSION_PATTERN.matcher(ver.getOutput());
            if (m.find()) {
                status.setVersion(m.group(1));
            }
        } else {
            status.setProblem("CONTAINER_EXITED");
            status.setProblemDetail("伴生容器 " + CONTAINER_NAME + " 当前状态为 " + state + "，点击「启动」恢复服务");
        }
        return status;
    }

    @Override
    public void install(Path managedDir, final NginxTask task, Runnable prepareFiles) throws Exception {
        task.start("detect", "检查 Docker 环境与数据卷挂载");
        CommandRunner.Result cli = CommandRunner.run(5, "docker", "--version");
        if (!cli.isSuccess()) {
            throw new IllegalStateException("容器内未安装 docker CLI");
        }
        CommandRunner.Result daemon = CommandRunner.run(10, "docker", "version", "--format", "{{.Server.Version}}");
        if (!daemon.isSuccess()) {
            throw new IllegalStateException("无法连接 Docker Daemon: " + daemon.getOutput());
        }
        String hostNginxDir = resolveHostManagedDir(managedDir);
        if (hostNginxDir == null) {
            throw new IllegalStateException("无法解析 data/nginx 对应的宿主机挂载目录");
        }
        task.succeed("detect", "Docker " + daemon.getOutput().trim() + "，挂载路径 " + hostNginxDir);

        task.start("install", "拉取镜像 " + dockerImage);
        Consumer<String> logger = new Consumer<String>() {
            @Override
            public void accept(String line) {
                task.log(line);
            }
        };
        CommandRunner.Result pull = CommandRunner.run(Arrays.asList("docker", "pull", dockerImage), 300, logger);
        if (!pull.isSuccess()) {
            throw new IllegalStateException("拉取镜像失败：" + pull.getOutput());
        }
        task.succeed("install", "镜像就绪：" + dockerImage);

        task.start("configure", "生成托管配置文件");
        if (prepareFiles != null) {
            prepareFiles.run();
        }
        task.succeed("configure", "配置目录 " + managedDir.toAbsolutePath().normalize());

        task.start("start", "启动伴生容器 " + CONTAINER_NAME);
        CommandRunner.run(20, "docker", "rm", "-f", CONTAINER_NAME);
        CommandRunner.Result run = CommandRunner.run(Arrays.asList(
                "docker", "run", "-d",
                "--name", CONTAINER_NAME,
                "--network", "host",
                "--restart", "unless-stopped",
                "-v", hostNginxDir + ":" + CONTAINER_ROOT,
                dockerImage,
                "nginx", "-c", CONTAINER_ROOT + "/nginx.conf", "-g", "daemon off;"
        ), 60, logger);
        if (!run.isSuccess()) {
            throw new IllegalStateException("启动伴生容器失败：" + run.getOutput());
        }
        task.succeed("start", "容器已创建");

        task.start("verify", "校验伴生容器运行状态");
        Thread.sleep(1500);
        RuntimeStatus after = inspect(managedDir);
        if (!after.isRunning()) {
            CommandRunner.Result logs = CommandRunner.run(10, "docker", "logs", "--tail", "30", CONTAINER_NAME);
            throw new IllegalStateException("伴生容器启动后退出，最近日志：\n" + logs.getOutput());
        }
        task.succeed("verify", "nginx " + (after.getVersion() != null ? after.getVersion() : "") + " 运行中");
    }

    @Override
    public RuntimeActionResult test(Path managedDir) {
        RuntimeStatus st = inspect(managedDir);
        if (st.isRunning()) {
            CommandRunner.Result r = CommandRunner.run(30, "docker", "exec", CONTAINER_NAME,
                    "nginx", "-t", "-c", CONTAINER_ROOT + "/nginx.conf");
            return new RuntimeActionResult(r.isSuccess(), r.getOutput());
        }
        String hostNginxDir = resolveHostManagedDir(managedDir);
        if (hostNginxDir == null) {
            return new RuntimeActionResult(false, "无法解析宿主机挂载路径，无法测试配置");
        }
        String image = st.getBinary() != null ? st.getBinary() : dockerImage;
        CommandRunner.Result r = CommandRunner.run(30, "docker", "run", "--rm",
                "-v", hostNginxDir + ":" + CONTAINER_ROOT,
                image, "nginx", "-t", "-c", CONTAINER_ROOT + "/nginx.conf");
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult reload(Path managedDir) {
        CommandRunner.Result r = CommandRunner.run(30, "docker", "exec", CONTAINER_NAME,
                "nginx", "-s", "reload", "-c", CONTAINER_ROOT + "/nginx.conf");
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult start(Path managedDir) {
        CommandRunner.Result r = CommandRunner.run(30, "docker", "start", CONTAINER_NAME);
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult stop(Path managedDir) {
        CommandRunner.Result r = CommandRunner.run(30, "docker", "stop", CONTAINER_NAME);
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult restart(Path managedDir) {
        CommandRunner.Result r = CommandRunner.run(30, "docker", "restart", CONTAINER_NAME);
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public IncludeBackup ensureIncludes(Path managedDir, boolean needStream) {
        return IncludeBackup.noop();
    }

    @Override
    public void revertIncludes(IncludeBackup backup) {
        // Docker 模式由托管 nginx.conf 直接 include，无需改宿主机配置
    }

    @Override
    public boolean ensureStreamModule(Consumer<String> log) {
        return true;
    }

    private String resolveHostManagedDir(Path managedDir) {
        String absManaged = managedDir.toAbsolutePath().normalize().toString();
        String selfId = discoverSelfContainerId();
        if (selfId == null) {
            return null;
        }
        CommandRunner.Result insp = CommandRunner.run(10, "docker", "inspect", "--format", "{{json .Mounts}}", selfId);
        if (!insp.isSuccess()) {
            // 兜底尝试按固定容器名查找
            if (!"oci-start".equals(selfId)) {
                insp = CommandRunner.run(10, "docker", "inspect", "--format", "{{json .Mounts}}", "oci-start");
            }
            if (!insp.isSuccess()) {
                return null;
            }
        }
        try {
            JsonNode mounts = MAPPER.readTree(insp.getOutput().trim());
            if (mounts == null || !mounts.isArray()) {
                return null;
            }
            String bestDest = null;
            String bestSource = null;
            for (JsonNode m : mounts) {
                String dest = normalizePath(m.path("Destination").asText(""));
                String src = normalizePath(m.path("Source").asText(""));
                if (dest.isEmpty() || src.isEmpty()) {
                    continue;
                }
                if (absManaged.equals(dest) || absManaged.startsWith(dest + "/")) {
                    if (bestDest == null || dest.length() > bestDest.length()) {
                        bestDest = dest;
                        bestSource = src;
                    }
                }
            }
            if (bestDest == null) {
                return null;
            }
            String suffix = absManaged.substring(bestDest.length());
            return bestSource + suffix;
        } catch (Exception e) {
            log.warn("解析容器 Mounts 失败: {}", e.getMessage());
            return null;
        }
    }

    private String discoverSelfContainerId() {
        Path mountInfo = Paths.get("/proc/self/mountinfo");
        if (Files.isReadable(mountInfo)) {
            try {
                String text = new String(Files.readAllBytes(mountInfo), StandardCharsets.UTF_8);
                Matcher m = CONTAINER_ID_PATTERN.matcher(text);
                if (m.find()) {
                    return m.group(1);
                }
            } catch (IOException ignore) {
                // fallback
            }
        }
        String hostname = System.getenv("HOSTNAME");
        if (hostname != null && !hostname.trim().isEmpty()) {
            return hostname.trim();
        }
        return "oci-start";
    }

    private static String normalizePath(String p) {
        if (p == null) {
            return "";
        }
        String s = p.trim();
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
