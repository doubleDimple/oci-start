package com.doubledimple.ociserver.config.datamigration.cloud;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * SSRF guard for user-configured object storage endpoints.
 * Always blocks cloud metadata/link-local addresses; blocks RFC1918/loopback unless allowPrivateNetwork is enabled
 * for self-hosted open-source object storage (e.g., LAN MinIO / RustFS / Garage / NAS).
 */
public final class CloudEndpointGuard {
    private CloudEndpointGuard() {}

    public static URI validateAndNormalize(String rawEndpoint, boolean allowPrivateNetwork) {
        if (rawEndpoint == null || rawEndpoint.trim().isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidEndpoint", "对象存储 Endpoint 不能为空");
        }
        String trimmed = rawEndpoint.trim();
        while (trimmed.endsWith("/") && trimmed.length() > "https://".length()) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidEndpoint", "Endpoint URL 格式不正确");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidEndpoint", "Endpoint 仅支持 http 或 https 协议");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidEndpoint", "Endpoint 不能包含认证信息、查询参数或锚点");
        }
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidEndpoint", "Endpoint 缺少有效主机名");
        }
        checkHost(host, allowPrivateNetwork);
        return uri;
    }

    public static void checkHost(String host, boolean allowPrivateNetwork) {
        String lower = host.toLowerCase(Locale.ROOT);
        if ("metadata.google.internal".equals(lower) || "metadata".equals(lower) || "instance-data".equals(lower)) {
            throw new CloudBackupModels.CloudBackupException("cloud.blockedEndpoint", "禁止访问云实例元数据地址");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new CloudBackupModels.CloudBackupException("cloud.endpointUnreachable", "无法解析 Endpoint 域名: " + host);
        }
        if (addresses == null || addresses.length == 0) {
            throw new CloudBackupModels.CloudBackupException("cloud.endpointUnreachable", "无法解析 Endpoint 域名: " + host);
        }
        for (InetAddress addr : addresses) {
            if (isAlwaysBlocked(addr)) {
                throw new CloudBackupModels.CloudBackupException("cloud.blockedEndpoint", "禁止访问云元数据、链路本地或保留地址");
            }
            if (!allowPrivateNetwork && isPrivateOrLoopback(addr)) {
                throw new CloudBackupModels.CloudBackupException("cloud.privateEndpointBlocked",
                        "目标地址属于内网或本机地址；如为自建 MinIO/RustFS/NAS，请勾选「允许内网地址」");
            }
        }
    }

    private static boolean isAlwaysBlocked(InetAddress addr) {
        if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            int b2 = bytes[2] & 0xFF;
            int b3 = bytes[3] & 0xFF;
            // 169.254.0.0/16 (AWS/OCI/Azure/GCP metadata)
            if (b0 == 169 && b1 == 254) return true;
            // 100.100.100.200 (Alibaba Cloud metadata)
            if (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200) return true;
            // 0.0.0.0/8
            if (b0 == 0) return true;
        } else if (bytes.length == 16) {
            // fd00:ec2::254 (AWS IPv6 IMDS)
            if ((bytes[0] & 0xFF) == 0xFD && (bytes[1] & 0xFF) == 0x00
                    && (bytes[2] & 0xFF) == 0x0E && (bytes[3] & 0xFF) == 0xC2) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPrivateOrLoopback(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress()) return true;
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 100.64.0.0/10 CGNAT
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
        } else if (bytes.length == 16) {
            // fc00::/7 Unique Local Address
            int b0 = bytes[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }
}
