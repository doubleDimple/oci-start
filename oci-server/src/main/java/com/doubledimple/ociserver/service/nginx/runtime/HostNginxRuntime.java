package com.doubledimple.ociserver.service.nginx.runtime;

import com.doubledimple.ociserver.service.nginx.render.RenderContext;
import com.doubledimple.ociserver.service.nginx.task.NginxTask;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 宿主机 Nginx 运行时：探测并管理本机 nginx / openresty，与现有站点共存（只插标记 include）。
 */
@Slf4j
public class HostNginxRuntime implements NginxRuntime {

    public static final String HTTP_INCLUDE_MARKER = "# oci-start managed";
    public static final String STREAM_INCLUDE_MARKER = "# oci-start managed stream";

    private static final List<String> CANDIDATE_PATHS = Collections.unmodifiableList(Arrays.asList(
            "/usr/sbin/nginx",
            "/usr/local/nginx/sbin/nginx",
            "/usr/local/openresty/bin/openresty",
            "/www/server/nginx/sbin/nginx"
    ));

    private static final Pattern VERSION_PATTERN = Pattern.compile(
            "(?i)nginx\\s+version:\\s*(openresty|nginx)/([0-9]+\\.[0-9]+\\.[0-9]+)");
    private static final Pattern CONF_PATH_PATTERN = Pattern.compile("--conf-path=(\\S+)");
    private static final Pattern STREAM_DYNAMIC_PATTERN = Pattern.compile("--with-stream=dynamic\\b");
    private static final Pattern STREAM_STATIC_PATTERN = Pattern.compile("--with-stream(?!\\=dynamic)\\b");
    private static final Pattern LOAD_STREAM_PATTERN = Pattern.compile(
            "(?m)^\\s*load_module\\s+[^;]*ngx_stream_module[^;]*;");

    @Override
    public String mode() {
        return RenderContext.HOST;
    }

    @Override
    public String nginxRoot(Path managedDir) {
        return managedDir.toAbsolutePath().normalize().toString();
    }

    @Override
    public RuntimeStatus inspect(Path managedDir) {
        RuntimeStatus status = new RuntimeStatus();
        status.setMode(mode());
        status.setManagedDir(nginxRoot(managedDir));

        boolean linux = isLinux();
        boolean root = linux && isRoot();
        String binary = detectBinary();

        status.setPorts(linux ? inspectPorts() : defaultUnknownPorts());

        if (binary != null) {
            status.setInstalled(true);
            status.setBinary(binary);
            ParsedVersion info = parseVersionOutput(CommandRunner.run(10, binary, "-V").getOutput(), binary);
            status.setVersion(info.version);
            status.setFlavor(info.flavor);
            status.setConfPath(info.confPath);
            status.setRunning(isProcessRunning(info.flavor));

            boolean httpInc = isHttpIncludePresent(info.confPath, managedDir);
            status.setIncludeInstalled(httpInc);

            checkStreamSupport(info, status);
        } else {
            status.setInstalled(false);
            status.setRunning(false);
            status.setIncludeInstalled(false);
            status.setStreamSupported(false);
            status.setStreamProblem("尚未安装 Nginx");
        }

        if (!linux) {
            status.setCanInstall(false);
            status.setCanManage(false);
            status.setProblem("NOT_LINUX");
            status.setProblemDetail("当前系统不是 Linux，宿主机模式仅支持在 Linux 服务器上安装和管理 Nginx（配置预览与编辑不受影响）");
            return status;
        }

        if (!root) {
            status.setCanInstall(false);
            status.setCanManage(false);
            status.setProblem("NOT_ROOT");
            status.setProblemDetail("当前 oci-start 进程非 root 运行，无法修改主配置或重载 Nginx，请使用 root 运行或切换 Docker 模式");
            return status;
        }

        if (!status.isInstalled()) {
            String pm = detectPackageManager();
            if (pm != null) {
                status.setCanInstall(true);
                status.setCanManage(false);
            } else {
                status.setCanInstall(false);
                status.setCanManage(false);
                status.setProblem("NO_PACKAGE_MANAGER");
                status.setProblemDetail("未检测到 apt-get / dnf / yum 包管理器，请手动安装 Nginx 后刷新状态");
            }
            return status;
        }

        status.setCanInstall(false);
        status.setCanManage(true);
        if (!status.isIncludeInstalled()) {
            status.setProblem("INCLUDE_MISSING");
            status.setProblemDetail("Nginx 主配置 " + status.getConfPath()
                    + " 尚未引入 oci-start 托管配置，点击「应用配置」自动写入 include");
        }
        return status;
    }

    @Override
    public void install(Path managedDir, final NginxTask task, Runnable prepareFiles) throws Exception {
        task.start("detect", "检查操作系统、权限与已有 Nginx");
        if (!isLinux()) {
            throw new IllegalStateException("宿主机模式仅支持在 Linux 环境下安装 Nginx");
        }
        if (!isRoot()) {
            throw new IllegalStateException("需要 root 权限才能安装宿主机 Nginx");
        }
        String binary = detectBinary();
        String pm = detectPackageManager();
        if (binary == null && pm == null) {
            throw new IllegalStateException("未检测到 apt-get / dnf / yum，无法自动安装 Nginx");
        }
        task.succeed("detect", binary != null ? "检测到已有 " + binary : "使用包管理器 " + pm);

        if (binary == null) {
            task.start("install", "通过 " + pm + " 安装 Nginx");
            installPackages(pm, task);
            binary = detectBinary();
            if (binary == null) {
                throw new IllegalStateException("安装完成但未找到 nginx 可执行文件");
            }
            task.succeed("install", "已安装 " + binary);
        } else {
            task.skip("install", "本机已安装 " + binary);
        }

        task.start("configure", "写入托管配置并接入主配置");
        if (prepareFiles != null) {
            prepareFiles.run();
        }
        IncludeBackup backup = ensureIncludes(managedDir, false);
        RuntimeActionResult testRes = test(managedDir);
        if (!testRes.isOk()) {
            revertIncludes(backup);
            throw new IllegalStateException("nginx -t 校验失败：\n" + testRes.getOutput());
        }
        task.succeed("configure", "主配置 include 校验通过");

        task.start("start", "启动 / 重载 Nginx 服务");
        RuntimeStatus cur = inspect(managedDir);
        RuntimeActionResult actionRes = cur.isRunning() ? reload(managedDir) : start(managedDir);
        if (!actionRes.isOk()) {
            throw new IllegalStateException("启动 Nginx 失败：" + actionRes.getOutput());
        }
        task.succeed("start", cur.isRunning() ? "已重载运行中的 Nginx" : "Nginx 启动成功");

        task.start("verify", "检查运行状态与版本");
        RuntimeStatus after = inspect(managedDir);
        if (!after.isRunning()) {
            throw new IllegalStateException("Nginx 启动后未检测到运行进程");
        }
        task.succeed("verify", (after.getFlavor() != null ? after.getFlavor() : "nginx")
                + " " + (after.getVersion() != null ? after.getVersion() : "") + " 运行中");
    }

    @Override
    public RuntimeActionResult test(Path managedDir) {
        String binary = detectBinary();
        if (binary == null) {
            return new RuntimeActionResult(false, "未找到 nginx 二进制文件");
        }
        CommandRunner.Result r = CommandRunner.run(30, binary, "-t");
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult reload(Path managedDir) {
        String binary = detectBinary();
        if (binary == null) {
            return new RuntimeActionResult(false, "未找到 nginx 二进制文件");
        }
        CommandRunner.Result r = CommandRunner.run(30, binary, "-s", "reload");
        if (r.isSuccess()) {
            return new RuntimeActionResult(true, r.getOutput());
        }
        String service = resolveSystemdService(binary);
        if (service != null) {
            CommandRunner.Result sr = CommandRunner.run(30, "systemctl", "reload", service);
            if (sr.isSuccess()) {
                return new RuntimeActionResult(true, sr.getOutput().isEmpty() ? "reloaded " + service : sr.getOutput());
            }
        }
        return new RuntimeActionResult(false, r.getOutput());
    }

    @Override
    public RuntimeActionResult start(Path managedDir) {
        String binary = detectBinary();
        if (binary == null) {
            return new RuntimeActionResult(false, "未找到 nginx 二进制文件");
        }
        String service = resolveSystemdService(binary);
        if (service != null) {
            CommandRunner.Result r = CommandRunner.run(30, "systemctl", "start", service);
            if (r.isSuccess()) {
                return new RuntimeActionResult(true, r.getOutput().isEmpty() ? "started " + service : r.getOutput());
            }
        }
        CommandRunner.Result r = CommandRunner.run(30, binary);
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult stop(Path managedDir) {
        String binary = detectBinary();
        if (binary == null) {
            return new RuntimeActionResult(false, "未找到 nginx 二进制文件");
        }
        String service = resolveSystemdService(binary);
        if (service != null) {
            CommandRunner.Result r = CommandRunner.run(30, "systemctl", "stop", service);
            if (r.isSuccess()) {
                return new RuntimeActionResult(true, r.getOutput().isEmpty() ? "stopped " + service : r.getOutput());
            }
        }
        CommandRunner.Result r = CommandRunner.run(30, binary, "-s", "stop");
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public RuntimeActionResult restart(Path managedDir) {
        String binary = detectBinary();
        if (binary == null) {
            return new RuntimeActionResult(false, "未找到 nginx 二进制文件");
        }
        String service = resolveSystemdService(binary);
        if (service != null) {
            CommandRunner.Result r = CommandRunner.run(30, "systemctl", "restart", service);
            if (r.isSuccess()) {
                return new RuntimeActionResult(true, r.getOutput().isEmpty() ? "restarted " + service : r.getOutput());
            }
        }
        CommandRunner.run(15, binary, "-s", "stop");
        try {
            Thread.sleep(500);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        CommandRunner.Result r = CommandRunner.run(30, binary);
        return new RuntimeActionResult(r.isSuccess(), r.getOutput());
    }

    @Override
    public IncludeBackup ensureIncludes(Path managedDir, boolean needStream) throws IOException {
        String binary = detectBinary();
        if (binary == null) {
            return IncludeBackup.noop();
        }
        ParsedVersion info = parseVersionOutput(CommandRunner.run(10, binary, "-V").getOutput(), binary);
        if (info.confPath == null) {
            return IncludeBackup.noop();
        }
        Path confFile = Paths.get(info.confPath);
        if (!Files.isRegularFile(confFile)) {
            throw new IOException("Nginx 主配置文件不存在: " + confFile);
        }

        byte[] originalBytes = Files.readAllBytes(confFile);
        String original = new String(originalBytes, StandardCharsets.UTF_8);
        String root = nginxRoot(managedDir);

        String updated = insertHttpInclude(original, root + "/oci-http.conf");
        if (needStream) {
            updated = insertStreamInclude(updated, root + "/oci-stream.conf");
        }

        if (updated.equals(original)) {
            return IncludeBackup.noop();
        }

        // 首次修改前留存一次 .oci-start.bak 备份
        Path permanentBackup = Paths.get(confFile.toString() + ".oci-start.bak");
        if (!Files.exists(permanentBackup)) {
            Files.write(permanentBackup, originalBytes);
        }
        Files.write(confFile, updated.getBytes(StandardCharsets.UTF_8));
        return new IncludeBackup(confFile, originalBytes, true);
    }

    @Override
    public void revertIncludes(IncludeBackup backup) {
        if (backup == null || !backup.isModified() || backup.getConfFile() == null || backup.getOriginalBytes() == null) {
            return;
        }
        try {
            Files.write(backup.getConfFile(), backup.getOriginalBytes());
        } catch (IOException e) {
            log.error("回退宿主机 Nginx 主配置失败: {}", e.getMessage());
        }
    }

    @Override
    public boolean ensureStreamModule(Consumer<String> logger) {
        if (!isLinux() || !isRoot()) {
            return false;
        }
        String pm = detectPackageManager();
        if (pm == null) {
            return false;
        }
        if ("apt-get".equals(pm)) {
            Map<String, String> env = new HashMap<String, String>();
            env.put("DEBIAN_FRONTEND", "noninteractive");
            CommandRunner.Result r = CommandRunner.run(
                    Arrays.asList("apt-get", "install", "-y", "libnginx-mod-stream"), env, 180, logger);
            return r.isSuccess();
        }
        CommandRunner.Result r = CommandRunner.run(Arrays.asList(pm, "install", "-y", "nginx-mod-stream"), 180, logger);
        return r.isSuccess();
    }

    /**
     * 在主配置的第一个非注释 http { 块开头插入托管 include；幂等（已有则原地更新路径）。
     */
    public static String insertHttpInclude(String confContent, String httpIncludePath) {
        if (confContent == null) {
            throw new IllegalArgumentException("主配置内容为空");
        }
        String directiveLine = "    include " + httpIncludePath + "; " + HTTP_INCLUDE_MARKER;

        // 幂等检查：是否已有非注释的 # oci-start managed（排除 # oci-start managed stream）
        String[] lines = confContent.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith("#") && trimmed.contains(HTTP_INCLUDE_MARKER)
                    && !trimmed.contains(STREAM_INCLUDE_MARKER)) {
                if (trimmed.equals(directiveLine.trim())) {
                    return confContent;
                }
                lines[i] = directiveLine;
                return joinLines(lines);
            }
        }

        int insertPos = findHttpBlockOpenBrace(confContent);
        if (insertPos < 0) {
            throw new IllegalStateException("未在 Nginx 主配置中找到 http { } 块，无法自动接入");
        }
        String before = confContent.substring(0, insertPos + 1);
        String after = confContent.substring(insertPos + 1);
        if (after.startsWith("\r\n")) {
            return before + "\r\n" + directiveLine + after;
        }
        if (after.startsWith("\n")) {
            return before + "\n" + directiveLine + after;
        }
        return before + "\n" + directiveLine + "\n" + after;
    }

    /**
     * 在主配置顶层末尾插入托管 stream include；幂等。
     */
    public static String insertStreamInclude(String confContent, String streamIncludePath) {
        if (confContent == null) {
            throw new IllegalArgumentException("主配置内容为空");
        }
        String directiveLine = "include " + streamIncludePath + "; " + STREAM_INCLUDE_MARKER;

        String[] lines = confContent.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith("#") && trimmed.contains(STREAM_INCLUDE_MARKER)) {
                if (trimmed.equals(directiveLine)) {
                    return confContent;
                }
                lines[i] = directiveLine;
                return joinLines(lines);
            }
        }

        StringBuilder sb = new StringBuilder(confContent);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        sb.append('\n').append(directiveLine).append('\n');
        return sb.toString();
    }

    private static int findHttpBlockOpenBrace(String content) {
        int len = content.length();
        boolean inComment = false;
        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (inComment) {
                if (c == '\n') {
                    inComment = false;
                }
                continue;
            }
            if (c == '#') {
                inComment = true;
                continue;
            }
            if (c == 'h' && i + 4 <= len && content.startsWith("http", i)) {
                boolean leftOk = (i == 0) || Character.isWhitespace(content.charAt(i - 1)) || content.charAt(i - 1) == '}';
                int j = i + 4;
                boolean rightOk = j < len && (Character.isWhitespace(content.charAt(j)) || content.charAt(j) == '{');
                if (leftOk && rightOk) {
                    while (j < len && Character.isWhitespace(content.charAt(j))) {
                        j++;
                    }
                    if (j < len && content.charAt(j) == '{') {
                        return j;
                    }
                }
            }
        }
        return -1;
    }

    private static String joinLines(String[] lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    public static ParsedVersion parseVersionOutput(String output, String binary) {
        ParsedVersion pv = new ParsedVersion();
        if (output != null) {
            Matcher vm = VERSION_PATTERN.matcher(output);
            if (vm.find()) {
                pv.flavor = vm.group(1).toLowerCase(Locale.ROOT);
                pv.version = vm.group(2);
            }
            Matcher cm = CONF_PATH_PATTERN.matcher(output);
            if (cm.find()) {
                pv.confPath = cm.group(1);
            }
            pv.streamStatic = STREAM_STATIC_PATTERN.matcher(output).find();
            pv.streamDynamic = STREAM_DYNAMIC_PATTERN.matcher(output).find();
        }
        if (pv.flavor == null && binary != null) {
            pv.flavor = binary.toLowerCase(Locale.ROOT).contains("openresty") ? "openresty" : "nginx";
        }
        if (pv.confPath == null) {
            pv.confPath = "openresty".equals(pv.flavor)
                    ? "/usr/local/openresty/nginx/conf/nginx.conf"
                    : "/etc/nginx/nginx.conf";
        }
        return pv;
    }

    public static class ParsedVersion {
        public String flavor;
        public String version;
        public String confPath;
        public boolean streamStatic;
        public boolean streamDynamic;
    }

    private void checkStreamSupport(ParsedVersion info, RuntimeStatus status) {
        if (info.streamStatic) {
            status.setStreamSupported(true);
            status.setStreamProblem(null);
            return;
        }
        if (info.streamDynamic) {
            if (isDynamicStreamLoaded(info.confPath)) {
                status.setStreamSupported(true);
                status.setStreamProblem(null);
            } else {
                status.setStreamSupported(false);
                status.setStreamProblem("Nginx 已支持动态 Stream 模块但未加载，请安装 libnginx-mod-stream / nginx-mod-stream");
            }
            return;
        }
        status.setStreamSupported(false);
        status.setStreamProblem("当前 Nginx 编译时未包含 --with-stream 模块，无法启用 TCP/UDP Stream 转发");
    }

    private boolean isDynamicStreamLoaded(String confPath) {
        File modDir = new File("/etc/nginx/modules-enabled");
        if (modDir.isDirectory()) {
            File[] files = modDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().toLowerCase(Locale.ROOT).contains("stream") && f.getName().endsWith(".conf")) {
                        return true;
                    }
                }
            }
        }
        if (confPath != null) {
            Path p = Paths.get(confPath);
            if (Files.isRegularFile(p)) {
                try {
                    String content = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                    if (LOAD_STREAM_PATTERN.matcher(content).find()) {
                        return true;
                    }
                } catch (IOException ignore) {
                    // ignore
                }
            }
        }
        return false;
    }

    private boolean isHttpIncludePresent(String confPath, Path managedDir) {
        if (confPath == null) {
            return false;
        }
        Path p = Paths.get(confPath);
        if (!Files.isRegularFile(p)) {
            return false;
        }
        try {
            String expected = nginxRoot(managedDir) + "/oci-http.conf";
            String content = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            for (String line : content.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("#") && trimmed.contains(expected)) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private void installPackages(String pm, final NginxTask task) {
        Consumer<String> logger = new Consumer<String>() {
            @Override
            public void accept(String line) {
                task.log(line);
            }
        };
        if ("apt-get".equals(pm)) {
            Map<String, String> env = new HashMap<String, String>();
            env.put("DEBIAN_FRONTEND", "noninteractive");
            CommandRunner.Result upd = CommandRunner.run(Arrays.asList("apt-get", "update"), env, 180, logger);
            if (!upd.isSuccess()) {
                throw new IllegalStateException("apt-get update 失败");
            }
            CommandRunner.Result inst = CommandRunner.run(
                    Arrays.asList("apt-get", "install", "-y", "nginx", "libnginx-mod-stream"), env, 300, logger);
            if (!inst.isSuccess()) {
                CommandRunner.Result fallback = CommandRunner.run(
                        Arrays.asList("apt-get", "install", "-y", "nginx"), env, 300, logger);
                if (!fallback.isSuccess()) {
                    throw new IllegalStateException("apt-get install nginx 失败");
                }
            }
            return;
        }
        CommandRunner.Result inst = CommandRunner.run(
                Arrays.asList(pm, "install", "-y", "nginx", "nginx-mod-stream"), 300, logger);
        if (!inst.isSuccess()) {
            CommandRunner.Result fallback = CommandRunner.run(Arrays.asList(pm, "install", "-y", "nginx"), 300, logger);
            if (!fallback.isSuccess()) {
                throw new IllegalStateException(pm + " install nginx 失败");
            }
        }
    }

    private String detectBinary() {
        String viaWhich = which("nginx");
        if (viaWhich != null) {
            return viaWhich;
        }
        for (String candidate : CANDIDATE_PATHS) {
            File f = new File(candidate);
            if (f.isFile() && f.canExecute()) {
                return candidate;
            }
        }
        return which("openresty");
    }

    private String which(String cmd) {
        CommandRunner.Result r = CommandRunner.run(5, "which", cmd);
        if (r.isSuccess() && r.getOutput() != null) {
            String p = r.getOutput().trim();
            if (!p.isEmpty() && new File(p).isFile()) {
                return p;
            }
        }
        return null;
    }

    private String detectPackageManager() {
        if (which("apt-get") != null) {
            return "apt-get";
        }
        if (which("dnf") != null) {
            return "dnf";
        }
        if (which("yum") != null) {
            return "yum";
        }
        return null;
    }

    private boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private boolean isRoot() {
        CommandRunner.Result r = CommandRunner.run(5, "id", "-u");
        return r.isSuccess() && "0".equals(r.getOutput().trim());
    }

    private boolean isProcessRunning(String flavor) {
        if ("openresty".equals(flavor)) {
            if (CommandRunner.run(5, "pgrep", "-x", "openresty").isSuccess()) {
                return true;
            }
        }
        if (CommandRunner.run(5, "pgrep", "-x", "nginx").isSuccess()) {
            return true;
        }
        CommandRunner.Result sys = CommandRunner.run(5, "systemctl", "is-active",
                "openresty".equals(flavor) ? "openresty" : "nginx");
        return sys.isSuccess() && "active".equals(sys.getOutput().trim());
    }

    private String resolveSystemdService(String binary) {
        if (which("systemctl") == null) {
            return null;
        }
        String candidate = binary.toLowerCase(Locale.ROOT).contains("openresty") ? "openresty" : "nginx";
        CommandRunner.Result r = CommandRunner.run(5, "systemctl", "list-unit-files", candidate + ".service");
        if (r.isSuccess() && r.getOutput().contains(candidate + ".service")) {
            return candidate;
        }
        return null;
    }

    private List<RuntimeStatus.PortStatus> inspectPorts() {
        List<RuntimeStatus.PortStatus> list = new ArrayList<RuntimeStatus.PortStatus>();
        CommandRunner.Result r = CommandRunner.run(5, "ss", "-ltnp");
        String out = r.isSuccess() ? r.getOutput() : "";
        list.add(parsePortFromSs(out, 80));
        list.add(parsePortFromSs(out, 443));
        return list;
    }

    private RuntimeStatus.PortStatus parsePortFromSs(String ssOutput, int port) {
        if (ssOutput == null || ssOutput.isEmpty()) {
            return new RuntimeStatus.PortStatus(port, false, null);
        }
        Pattern portPat = Pattern.compile("(?:^|\\s)(?:\\*|[0-9.]+|\\[[0-9a-fA-F:]*\\]):" + port + "\\s");
        Pattern procPat = Pattern.compile("users:\\(\\(\"([^\"]+)\"");
        for (String line : ssOutput.split("\\r?\\n")) {
            if (portPat.matcher(line).find()) {
                Matcher pm = procPat.matcher(line);
                String proc = pm.find() ? pm.group(1) : null;
                return new RuntimeStatus.PortStatus(port, true, proc);
            }
        }
        return new RuntimeStatus.PortStatus(port, false, null);
    }

    private List<RuntimeStatus.PortStatus> defaultUnknownPorts() {
        List<RuntimeStatus.PortStatus> list = new ArrayList<RuntimeStatus.PortStatus>();
        list.add(new RuntimeStatus.PortStatus(80, null, null));
        list.add(new RuntimeStatus.PortStatus(443, null, null));
        return list;
    }
}
