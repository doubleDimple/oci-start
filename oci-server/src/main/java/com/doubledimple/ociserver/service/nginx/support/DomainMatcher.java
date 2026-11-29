package com.doubledimple.ociserver.service.nginx.support;

import java.util.Collection;
import java.util.Locale;

/**
 * 证书域名覆盖判断：通配符只覆盖一级（*.a.com 覆盖 x.a.com，不覆盖 a.com 与 y.x.a.com）
 */
public final class DomainMatcher {

    private DomainMatcher() {
    }

    public static boolean covers(String certName, String host) {
        if (certName == null || host == null) {
            return false;
        }
        String pattern = certName.trim().toLowerCase(Locale.ROOT);
        String target = host.trim().toLowerCase(Locale.ROOT);
        if (pattern.isEmpty() || target.isEmpty()) {
            return false;
        }
        if (pattern.equals(target)) {
            return true;
        }
        if (!pattern.startsWith("*.") || target.startsWith("*.")) {
            return false;
        }
        String suffix = pattern.substring(1); // ".a.com"
        if (!target.endsWith(suffix) || target.length() <= suffix.length()) {
            return false;
        }
        String label = target.substring(0, target.length() - suffix.length());
        return !label.contains(".");
    }

    public static boolean coversAny(Collection<String> certNames, String host) {
        if (certNames == null) {
            return false;
        }
        for (String name : certNames) {
            if (covers(name, host)) {
                return true;
            }
        }
        return false;
    }

    public static boolean coversAll(Collection<String> certNames, Collection<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return false;
        }
        for (String host : hosts) {
            if (!coversAny(certNames, host)) {
                return false;
            }
        }
        return true;
    }
}
