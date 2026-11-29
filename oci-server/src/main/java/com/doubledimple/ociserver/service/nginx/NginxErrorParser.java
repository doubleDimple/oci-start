package com.doubledimple.ociserver.service.nginx;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 nginx -t 输出中的错误行，例如：
 * nginx: [emerg] unknown directive "foo" in /etc/nginx/oci/sites/site-1.conf:12
 * 2026/11/21 10:00:00 [emerg] 1#1: host not found in upstream "x" in /etc/nginx/oci/sites/site-2.conf:9
 */
public final class NginxErrorParser {

    private static final Pattern LEVEL_LINE = Pattern.compile(
            "\\[(emerg|alert|crit|error)\\]\\s*(?:\\d+#\\d+:\\s*)?(?:\\*\\d+\\s+)?(.*)$");
    private static final Pattern LOCATION = Pattern.compile("^(.*?)\\s+in\\s+(/\\S+?):(\\d+)\\s*$");

    private NginxErrorParser() {
    }

    public static ErrorLine parse(String output) {
        if (output == null || output.trim().isEmpty()) {
            return null;
        }
        ErrorLine fallback = null;
        for (String raw : output.split("\\r?\\n")) {
            Matcher m = LEVEL_LINE.matcher(raw.trim());
            if (!m.find()) {
                continue;
            }
            String body = m.group(2).trim();
            Matcher loc = LOCATION.matcher(body);
            if (loc.matches()) {
                return new ErrorLine(loc.group(2), Integer.valueOf(loc.group(3)), loc.group(1).trim());
            }
            if (fallback == null) {
                fallback = new ErrorLine(null, null, body);
            }
        }
        return fallback;
    }

    @Data
    @AllArgsConstructor
    public static class ErrorLine {
        private String file;
        private Integer line;
        private String message;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("file", file);
            m.put("line", line);
            m.put("message", message);
            return m;
        }
    }
}
