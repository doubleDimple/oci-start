package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.ociserver.pojo.request.CloudflareConfig;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Nginx / SSL / 一键反代专用的 Cloudflare API v4 客户端：
 * 1. 基于 OkHttp，完整支持 PATCH（修改 SSL 模式）；
 * 2. 支持最长后缀 Zone 匹配（正确处理 .co.uk / .com.cn 等多级公共后缀）；
 * 3. 兼容 Global API Key (X-Auth-Email + X-Auth-Key) 与 Scoped API Token (Bearer)；
 * 4. 封装单条 A 记录 upsert、ACME TXT 增删、Origin CA 签发、SSL 模式查询/切换。
 */
@Slf4j
@Component
public class CloudflareEdgeClient {

    private static final String API_BASE = "https://api.cloudflare.com/client/v4";
    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    @Resource
    private SystemConfigService systemConfigService;

    @Data
    @AllArgsConstructor
    public static class ZoneInfo {
        private String id;
        private String name;
        private String status;
    }

    @Data
    @AllArgsConstructor
    public static class TxtRecordRef {
        private String zoneId;
        private String recordId;
        private String recordName;
    }

    @Data
    @AllArgsConstructor
    public static class UpsertResult {
        private String recordId;
        private boolean created;
    }

    public CloudflareConfig getConfig() {
        return systemConfigService.getCloudflareConfig();
    }

    public String checkConfigProblem() {
        CloudflareConfig cfg = getConfig();
        if (cfg == null || !cfg.isEnabled()) {
            return "Cloudflare 未启用，请前往系统设置开启并配置 API 凭证";
        }
        if (StringUtils.isBlank(cfg.getApiToken())) {
            return "Cloudflare API Token / Key 未配置";
        }
        return null;
    }

    public boolean isReady() {
        return checkConfigProblem() == null;
    }

    public List<ZoneInfo> listZones() {
        List<ZoneInfo> zones = new ArrayList<ZoneInfo>();
        int page = 1;
        int perPage = 50;
        while (true) {
            JsonNode root = call("GET", API_BASE + "/zones?page=" + page + "&per_page=" + perPage, null, false);
            JsonNode result = root.get("result");
            if (result != null && result.isArray()) {
                for (JsonNode z : result) {
                    zones.add(new ZoneInfo(
                            z.path("id").asText(""),
                            z.path("name").asText("").toLowerCase(Locale.ROOT),
                            z.path("status").asText("")
                    ));
                }
            }
            int totalPages = root.path("result_info").path("total_pages").asInt(1);
            if (page >= totalPages || result == null || result.size() == 0) {
                break;
            }
            page++;
        }
        return zones;
    }

    /**
     * 最长后缀匹配查找域名所属的 Cloudflare Zone（支持 .co.uk / .com.cn 等）
     */
    public ZoneInfo findZoneByDomain(String domain) {
        if (StringUtils.isBlank(domain)) {
            throw new IllegalArgumentException("域名不能为空");
        }
        String normalized = domain.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("*.")) {
            normalized = normalized.substring(2);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }

        List<ZoneInfo> zones = listZones();
        ZoneInfo best = matchLongestZone(zones, normalized);
        if (best == null) {
            throw new IllegalStateException("在当前 Cloudflare 账号下未找到域名 " + domain + " 对应的 Zone");
        }
        return best;
    }

    public static ZoneInfo matchLongestZone(List<ZoneInfo> zones, String normalizedDomain) {
        if (zones == null || normalizedDomain == null) {
            return null;
        }
        List<ZoneInfo> sorted = new ArrayList<ZoneInfo>(zones);
        Collections.sort(sorted, new Comparator<ZoneInfo>() {
            @Override
            public int compare(ZoneInfo a, ZoneInfo b) {
                int la = a.getName() == null ? 0 : a.getName().length();
                int lb = b.getName() == null ? 0 : b.getName().length();
                return Integer.compare(lb, la);
            }
        });
        for (ZoneInfo z : sorted) {
            if (z.getName() == null || z.getName().isEmpty()) {
                continue;
            }
            String zn = z.getName().toLowerCase(Locale.ROOT);
            if (normalizedDomain.equals(zn) || normalizedDomain.endsWith("." + zn)) {
                return z;
            }
        }
        return null;
    }

    /**
     * 添加 ACME DNS-01 TXT 记录
     */
    public TxtRecordRef addAcmeTxtRecord(String domain, String recordName, String recordValue) {
        ZoneInfo zone = findZoneByDomain(domain);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("type", "TXT");
        body.put("name", recordName);
        body.put("content", recordValue);
        body.put("ttl", 60);

        JsonNode root = call("POST", API_BASE + "/zones/" + zone.getId() + "/dns_records", body, false);
        String recordId = root.path("result").path("id").asText("");
        if (recordId.isEmpty()) {
            throw new IllegalStateException("Cloudflare 添加 TXT 记录未返回记录 ID");
        }
        return new TxtRecordRef(zone.getId(), recordId, recordName);
    }

    public void deleteDnsRecordQuietly(String zoneId, String recordId) {
        if (StringUtils.isBlank(zoneId) || StringUtils.isBlank(recordId)) {
            return;
        }
        try {
            call("DELETE", API_BASE + "/zones/" + zoneId + "/dns_records/" + recordId, null, false);
        } catch (Exception e) {
            log.warn("清理 Cloudflare DNS 记录失败 zone={}, id={}: {}", zoneId, recordId, e.getMessage());
        }
    }

    /**
     * Upsert 单条 A 记录（不触碰根域或 www）
     */
    public UpsertResult upsertARecord(String zoneId, String fullDomain, String ip, boolean proxied) {
        try {
            String queryUrl = API_BASE + "/zones/" + zoneId + "/dns_records?type=A&name="
                    + URLEncoder.encode(fullDomain, "UTF-8");
            JsonNode existingRoot = call("GET", queryUrl, null, false);
            JsonNode existingList = existingRoot.get("result");

            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("type", "A");
            payload.put("name", fullDomain);
            payload.put("content", ip);
            payload.put("ttl", 1);
            payload.put("proxied", proxied);

            if (existingList != null && existingList.isArray() && existingList.size() > 0) {
                String existingId = existingList.get(0).path("id").asText();
                call("PUT", API_BASE + "/zones/" + zoneId + "/dns_records/" + existingId, payload, false);
                return new UpsertResult(existingId, false);
            }
            JsonNode created = call("POST", API_BASE + "/zones/" + zoneId + "/dns_records", payload, false);
            return new UpsertResult(created.path("result").path("id").asText(""), true);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("写入 Cloudflare A 记录失败: " + e.getMessage(), e);
        }
    }

    /**
     * 查询 Zone 当前 SSL/TLS 加密模式（off / flexible / full / strict）
     */
    public String getZoneSslMode(String zoneId) {
        JsonNode root = call("GET", API_BASE + "/zones/" + zoneId + "/settings/ssl", null, false);
        return root.path("result").path("value").asText("");
    }

    /**
     * 修改 Zone SSL/TLS 加密模式（例如 strict）
     */
    public void setZoneSslMode(String zoneId, String mode) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("value", mode);
        call("PATCH", API_BASE + "/zones/" + zoneId + "/settings/ssl", payload, false);
    }

    /**
     * 签发 Cloudflare Origin CA 证书（15 年 = 5475 天）
     */
    public String createOriginCertificate(List<String> hostnames, String keyType, String csrPem) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("hostnames", hostnames);
        payload.put("requested_validity", 5475);
        payload.put("request_type", "EC256".equalsIgnoreCase(keyType) ? "origin-ecc" : "origin-rsa");
        payload.put("csr", csrPem);

        JsonNode root = call("POST", API_BASE + "/certificates", payload, true);
        String certPem = root.path("result").path("certificate").asText("");
        if (certPem.isEmpty()) {
            throw new IllegalStateException("Cloudflare Origin CA 未返回证书内容");
        }
        return certPem;
    }

    private JsonNode call(String method, String url, Object bodyObj, boolean originCaEndpoint) {
        String problem = checkConfigProblem();
        if (problem != null) {
            throw new IllegalStateException(problem);
        }
        CloudflareConfig cfg = getConfig();
        String token = cfg.getApiToken().trim();
        String email = cfg.getEmail() == null ? "" : cfg.getEmail().trim();

        // 若未填 email 或凭证明显不是 37 位 hex Global API Key，优先走 Bearer；否则先按 Global Key，再在 400/401/403 时回退 Bearer
        boolean preferBearer = email.isEmpty() || !token.matches("^[0-9a-fA-F]{37}$");

        String jsonBody = null;
        if (bodyObj != null) {
            try {
                jsonBody = MAPPER.writeValueAsString(bodyObj);
            } catch (Exception e) {
                throw new IllegalStateException("序列化 Cloudflare 请求失败", e);
            }
        }

        HttpResult first = executeOnce(method, url, jsonBody, token, email, preferBearer);
        if (first.ok) {
            return first.json;
        }
        // 如果首次使用认证方式被拒绝且另一种方式可用，自动尝试一次另一种认证头
        if ((first.httpCode == 400 || first.httpCode == 401 || first.httpCode == 403) && !email.isEmpty()) {
            HttpResult second = executeOnce(method, url, jsonBody, token, email, !preferBearer);
            if (second.ok) {
                return second.json;
            }
            // 对 Origin CA 403/10000 给出明确权限提示
            if (originCaEndpoint && (first.httpCode == 403 || second.httpCode == 403)) {
                throw new IllegalStateException("Cloudflare 权限不足（HTTP 403），无法签发 Origin CA 证书。"
                        + "请为 API Token 授予「Zone → SSL and Certificates → Edit」权限（或使用 Origin CA Key）");
            }
            throw new IllegalStateException("Cloudflare API 请求失败: " + second.errorMessage);
        }

        if (originCaEndpoint && first.httpCode == 403) {
            throw new IllegalStateException("Cloudflare 权限不足（HTTP 403），无法签发 Origin CA 证书。"
                    + "请为 API Token 授予「Zone → SSL and Certificates → Edit」权限");
        }
        throw new IllegalStateException("Cloudflare API 请求失败: " + first.errorMessage);
    }

    private HttpResult executeOnce(String method, String url, String jsonBody,
                                   String token, String email, boolean bearer) {
        Request.Builder rb = new Request.Builder().url(url);
        rb.header("Content-Type", "application/json");
        if (bearer) {
            rb.header("Authorization", "Bearer " + token);
        } else {
            rb.header("X-Auth-Email", email);
            rb.header("X-Auth-Key", token);
        }

        RequestBody reqBody = jsonBody != null ? RequestBody.create(JSON_TYPE, jsonBody) : null;
        if ("GET".equals(method)) {
            rb.get();
        } else if ("POST".equals(method)) {
            rb.post(reqBody != null ? reqBody : RequestBody.create(JSON_TYPE, "{}"));
        } else if ("PUT".equals(method)) {
            rb.put(reqBody != null ? reqBody : RequestBody.create(JSON_TYPE, "{}"));
        } else if ("PATCH".equals(method)) {
            rb.patch(reqBody != null ? reqBody : RequestBody.create(JSON_TYPE, "{}"));
        } else if ("DELETE".equals(method)) {
            if (reqBody != null) {
                rb.delete(reqBody);
            } else {
                rb.delete();
            }
        }

        try (Response resp = httpClient.newCall(rb.build()).execute()) {
            String respText = resp.body() != null ? resp.body().string() : "";
            JsonNode root = null;
            if (!respText.isEmpty()) {
                try {
                    root = MAPPER.readTree(respText);
                } catch (Exception ignore) {
                    // non-json response
                }
            }
            boolean apiSuccess = resp.isSuccessful() && root != null && root.path("success").asBoolean(false);
            if (apiSuccess) {
                return new HttpResult(true, resp.code(), root, null);
            }
            String err = extractError(root, resp.code(), respText);
            return new HttpResult(false, resp.code(), root, err);
        } catch (IOException e) {
            return new HttpResult(false, 0, null, e.getMessage());
        }
    }

    private String extractError(JsonNode root, int httpCode, String raw) {
        if (root != null && root.has("errors") && root.get("errors").isArray() && root.get("errors").size() > 0) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode e : root.get("errors")) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                int code = e.path("code").asInt(0);
                String msg = e.path("message").asText("");
                if (code > 0) {
                    sb.append("[").append(code).append("] ");
                }
                sb.append(msg);
            }
            return sb.toString();
        }
        return "HTTP " + httpCode + (raw != null && !raw.isEmpty() ? ": " + raw.substring(0, Math.min(200, raw.length())) : "");
    }

    private static class HttpResult {
        final boolean ok;
        final int httpCode;
        final JsonNode json;
        final String errorMessage;

        HttpResult(boolean ok, int httpCode, JsonNode json, String errorMessage) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.json = json;
            this.errorMessage = errorMessage;
        }
    }
}
