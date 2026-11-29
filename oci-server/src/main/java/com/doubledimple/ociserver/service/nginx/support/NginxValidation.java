package com.doubledimple.ociserver.service.nginx.support;

import com.google.common.net.InetAddresses;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 写入 nginx 配置的字段校验。原则：除 extraConfig（原样追加，仅校验花括号配平）外，
 * 任何会渲染进配置的字段都不允许出现空白、分号、花括号、引号等可注入字符。
 */
public final class NginxValidation {

    private NginxValidation() {
    }

    private static final Pattern DOMAIN = Pattern.compile(
            "^(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern TARGET_URL = Pattern.compile(
            "^(https?)://(\\[[0-9a-fA-F:.]+\\]|[A-Za-z0-9.-]+)(:(\\d{1,5}))?(/[^\\s;{}'\"\\\\]*)?$");
    private static final Pattern UPSTREAM_ADDRESS = Pattern.compile(
            "^(\\[[0-9a-fA-F:.]+\\]|[A-Za-z0-9.-]+):(\\d{1,5})$");
    private static final Pattern LOCATION_PATH = Pattern.compile("^/[A-Za-z0-9._~%@+=:,/-]*$");
    private static final Pattern HOST_HEADER = Pattern.compile("^(\\$[a-z_]+|[A-Za-z0-9.-]+(:\\d{1,5})?)$");
    private static final Pattern BODY_SIZE = Pattern.compile("^\\d{1,6}[kKmMgG]?$");
    private static final Pattern STATIC_INDEX = Pattern.compile("^[A-Za-z0-9._-]+( [A-Za-z0-9._-]+)*$");
    private static final Pattern REDIRECT_URL = Pattern.compile("^https?://[^\\s;{}'\"\\\\]+$");
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9._@-]{1,64}$");
    private static final Pattern REALM = Pattern.compile("^[^\"\\\\\\r\\n;{}$]{1,64}$");
    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$");
    private static final Pattern STATIC_ROOT = Pattern.compile("^/[A-Za-z0-9._/-]+$");

    private static final List<String> FORBIDDEN_ROOTS = Collections.unmodifiableList(Arrays.asList(
            "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib32", "/lib64", "/boot", "/proc", "/sys", "/dev",
            "/run", "/var/run", "/var/lib", "/var/log", "/root", "/tmp"));

    public static String normalizeDomain(String domain) {
        if (domain == null) {
            return null;
        }
        String d = domain.trim().toLowerCase(Locale.ROOT);
        while (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    public static boolean isValidDomain(String domain) {
        return domain != null && domain.length() <= 253 && DOMAIN.matcher(domain).matches();
    }

    /** 规范化 + 校验 + 去重；失败抛 IllegalArgumentException */
    public static List<String> normalizeDomains(List<String> input, String fieldLabel) {
        Set<String> out = new LinkedHashSet<String>();
        if (input != null) {
            for (String raw : input) {
                String d = normalizeDomain(raw);
                if (d == null || d.isEmpty()) {
                    continue;
                }
                if (!isValidDomain(d)) {
                    throw new IllegalArgumentException(fieldLabel + "格式不正确: " + raw);
                }
                out.add(d);
            }
        }
        return new ArrayList<String>(out);
    }

    public static boolean isValidTargetUrl(String url) {
        if (url == null) {
            return false;
        }
        Matcher m = TARGET_URL.matcher(url.trim());
        if (!m.matches()) {
            return false;
        }
        return m.group(4) == null || isValidPort(Integer.parseInt(m.group(4)));
    }

    public static boolean isValidUpstreamAddress(String address) {
        if (address == null) {
            return false;
        }
        Matcher m = UPSTREAM_ADDRESS.matcher(address.trim());
        return m.matches() && isValidPort(Integer.parseInt(m.group(2)));
    }

    public static boolean isValidPort(Integer port) {
        return port != null && port >= 1 && port <= 65535;
    }

    public static boolean isValidLocationPath(String path) {
        return path != null && path.length() <= 200 && LOCATION_PATH.matcher(path).matches();
    }

    public static boolean isValidHostHeader(String host) {
        return host != null && host.length() <= 255 && HOST_HEADER.matcher(host).matches();
    }

    public static boolean isValidBodySize(String size) {
        return size != null && BODY_SIZE.matcher(size).matches();
    }

    public static boolean isValidStaticIndex(String index) {
        return index != null && index.length() <= 200 && STATIC_INDEX.matcher(index).matches();
    }

    public static boolean isValidRedirectUrl(String url) {
        return url != null && url.length() <= 1000 && REDIRECT_URL.matcher(url).matches();
    }

    public static boolean isValidUsername(String username) {
        return username != null && USERNAME.matcher(username).matches();
    }

    public static boolean isValidRealm(String realm) {
        return realm != null && REALM.matcher(realm).matches();
    }

    public static boolean isValidIpv4(String ip) {
        return ip != null && IPV4.matcher(ip.trim()).matches();
    }

    /** IPv4 / IPv6 地址或 CIDR（nginx allow/deny 接受的格式） */
    public static boolean isValidIpOrCidr(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        String[] parts = v.split("/", -1);
        if (parts.length > 2 || parts[0].isEmpty()) {
            return false;
        }
        String ip = parts[0];
        boolean v4 = isValidIpv4(ip);
        boolean v6 = !v4 && ip.contains(":") && ip.matches("^[0-9a-fA-F:.]+$") && InetAddresses.isInetAddress(ip);
        if (!v4 && !v6) {
            return false;
        }
        if (parts.length == 1) {
            return true;
        }
        if (!parts[1].matches("^\\d{1,3}$")) {
            return false;
        }
        int mask = Integer.parseInt(parts[1]);
        return v4 ? mask <= 32 : mask <= 128;
    }

    public static List<String> normalizeIpList(List<String> input, String fieldLabel) {
        Set<String> out = new LinkedHashSet<String>();
        if (input != null) {
            for (String raw : input) {
                if (raw == null || raw.trim().isEmpty()) {
                    continue;
                }
                if (!isValidIpOrCidr(raw)) {
                    throw new IllegalArgumentException(fieldLabel + "包含无效的 IP/CIDR: " + raw);
                }
                out.add(raw.trim());
            }
        }
        if (out.size() > 1000) {
            throw new IllegalArgumentException(fieldLabel + "最多 1000 条");
        }
        return new ArrayList<String>(out);
    }

    /**
     * extraConfig 原样写入 server{}，只要求花括号配平且不提前闭合，防止跳出 server 块。
     * 忽略 # 注释与引号内的字符。
     */
    public static boolean isBalancedConfig(String text) {
        if (text == null) {
            return true;
        }
        int depth = 0;
        char quote = 0;
        boolean comment = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (comment) {
                if (c == '\n') {
                    comment = false;
                }
                continue;
            }
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '#') {
                comment = true;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0 && quote == 0;
    }

    /**
     * HOST 模式自定义静态根目录：绝对路径、无 ..、不落在系统目录
     */
    public static boolean isSafeStaticRoot(String path) {
        if (path == null || path.length() > 400 || !STATIC_ROOT.matcher(path).matches()) {
            return false;
        }
        if (path.contains("/../") || path.endsWith("/..") || path.contains("/./") || path.contains("//")) {
            return false;
        }
        String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        if (p.isEmpty() || p.lastIndexOf('/') == 0) {
            // 至少两级目录，例如 /srv/site
            return false;
        }
        for (String forbidden : FORBIDDEN_ROOTS) {
            if (p.equals(forbidden) || p.startsWith(forbidden + "/")) {
                return false;
            }
        }
        return true;
    }

    public static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
