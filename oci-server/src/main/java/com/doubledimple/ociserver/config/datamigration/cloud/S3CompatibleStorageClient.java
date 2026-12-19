package com.doubledimple.ociserver.config.datamigration.cloud;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight, zero-SDK S3-compatible client using OkHttp + AWS Signature V4.
 * Works with AWS S3, Cloudflare R2, OCI Object Storage S3, Aliyun OSS, Tencent COS, Huawei OBS, Qiniu Kodo,
 * Backblaze B2, and open-source platforms (MinIO, RustFS, Garage, SeaweedFS, Ceph RGW, CubeFS, etc.).
 */
public class S3CompatibleStorageClient implements BackupStorageClient {
    private static final DateTimeFormatter AMZ_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final DateTimeFormatter DATE_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    private final URI endpoint;
    private final String region;
    private final String bucket;
    private final String accessKey;
    private final String secretKey;
    private final boolean pathStyle;
    private final boolean allowPrivateNetwork;

    public S3CompatibleStorageClient(CloudBackupModels.StorageProfile profile) {
        this.allowPrivateNetwork = profile.isAllowPrivateNetwork();
        this.endpoint = CloudEndpointGuard.validateAndNormalize(profile.getEndpoint(), this.allowPrivateNetwork);
        this.bucket = requireNonBlank(profile.getBucket(), "cloud.invalidBucket", "Bucket 名称不能为空");
        if (!this.bucket.matches("[a-zA-Z0-9._-]{1,128}")) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidBucket", "Bucket 名称包含非法字符");
        }
        this.region = profile.getRegion() == null || profile.getRegion().trim().isEmpty()
                ? "us-east-1" : profile.getRegion().trim();
        this.accessKey = requireNonBlank(profile.getAccessKey(), "cloud.invalidCredentials", "Access Key 不能为空");
        this.secretKey = requireNonBlank(profile.getSecretKey(), "cloud.invalidCredentials", "Secret Key 不能为空");
        this.pathStyle = profile.isPathStyle() || isIpHost(this.endpoint.getHost());
    }

    @Override
    public void testConnection() {
        Map<String, String> query = new TreeMap<>();
        query.put("list-type", "2");
        query.put("max-keys", "1");
        try (Response response = execute("GET", "", query, new byte[0], null)) {
            ensureSuccess(response, "连接测试失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.connectionFailed", "连接对象存储失败: " + safeError(e));
        }
    }

    @Override
    public void putObject(String key, byte[] data, String contentType) {
        String cleanKey = normalizeKey(key);
        try (Response response = execute("PUT", cleanKey, Collections.<String, String>emptyMap(), data,
                contentType == null ? "application/octet-stream" : contentType)) {
            ensureSuccess(response, "上传备份失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.uploadFailed", "上传到对象存储失败: " + safeError(e));
        }
    }

    @Override
    public byte[] getObject(String key, int maxBytes) {
        String cleanKey = normalizeKey(key);
        try (Response response = execute("GET", cleanKey, Collections.<String, String>emptyMap(), new byte[0], null)) {
            ensureSuccess(response, "下载备份失败");
            ResponseBody body = response.body();
            if (body == null) {
                throw new CloudBackupModels.CloudBackupException("cloud.downloadFailed", "对象存储返回空内容");
            }
            long contentLength = body.contentLength();
            if (contentLength > maxBytes) {
                throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "备份文件超过 10 MiB 限制");
            }
            try (InputStream in = body.byteStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) {
                        throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "备份文件超过 10 MiB 限制");
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.downloadFailed", "从对象存储下载失败: " + safeError(e));
        }
    }

    @Override
    public List<CloudBackupModels.RemoteBackupObject> listObjects(String prefix) {
        Map<String, String> query = new TreeMap<>();
        query.put("list-type", "2");
        query.put("max-keys", "200");
        if (prefix != null && !prefix.isEmpty()) {
            query.put("prefix", prefix);
        }
        try (Response response = execute("GET", "", query, new byte[0], null)) {
            ensureSuccess(response, "列出远端备份失败");
            ResponseBody body = response.body();
            if (body == null) return Collections.emptyList();
            byte[] xmlBytes = readBounded(body.byteStream(), 2 * 1024 * 1024);
            return parseListObjectsXml(xmlBytes);
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.listFailed", "获取对象列表失败: " + safeError(e));
        }
    }

    @Override
    public void deleteObject(String key) {
        String cleanKey = normalizeKey(key);
        try (Response response = execute("DELETE", cleanKey, Collections.<String, String>emptyMap(), new byte[0], null)) {
            if (response.code() == 404) return;
            ensureSuccess(response, "删除远端备份失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.deleteFailed", "删除远端备份失败: " + safeError(e));
        }
    }

    private Response execute(String method, String objectKey, Map<String, String> queryParams,
                             byte[] payload, String contentType) throws Exception {
        String scheme = endpoint.getScheme();
        String baseHost = endpoint.getHost();
        int port = endpoint.getPort();
        String requestHost = pathStyle ? baseHost : (bucket + "." + baseHost);
        CloudEndpointGuard.checkHost(requestHost, allowPrivateNetwork);

        String hostHeader = formatHostHeader(scheme, requestHost, port);
        String basePath = endpoint.getRawPath();
        if (basePath == null) basePath = "";
        while (basePath.endsWith("/")) basePath = basePath.substring(0, basePath.length() - 1);

        StringBuilder pathBuilder = new StringBuilder();
        if (!basePath.isEmpty()) pathBuilder.append(basePath);
        if (pathStyle) {
            pathBuilder.append('/').append(urlEncode(bucket, false));
        }
        if (objectKey != null && !objectKey.isEmpty()) {
            pathBuilder.append('/').append(urlEncode(objectKey, true));
        } else if (pathBuilder.length() == 0) {
            pathBuilder.append('/');
        }
        String canonicalUri = pathBuilder.toString();

        String canonicalQuery = buildCanonicalQuery(queryParams);
        String url = scheme + "://" + hostHeader + canonicalUri + (canonicalQuery.isEmpty() ? "" : "?" + canonicalQuery);

        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);
        String payloadHash = sha256Hex(payload);

        TreeMap<String, String> headersToSign = new TreeMap<>();
        headersToSign.put("host", hostHeader);
        headersToSign.put("x-amz-content-sha256", payloadHash);
        headersToSign.put("x-amz-date", amzDate);

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (Map.Entry<String, String> entry : headersToSign.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue().trim()).append('\n');
            if (signedHeaders.length() > 0) signedHeaders.append(';');
            signedHeaders.append(entry.getKey());
        }

        String canonicalRequest = method + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;

        String credentialScope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = getSignatureKey(secretKey, dateStamp, region, "s3");
        String signature = hex(hmacSha256(signingKey, stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        Request.Builder req = new Request.Builder()
                .url(url)
                .header("Host", hostHeader)
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", payloadHash)
                .header("Authorization", authorization);

        if ("PUT".equals(method)) {
            MediaType mt = MediaType.parse(contentType == null ? "application/octet-stream" : contentType);
            req.put(RequestBody.create(payload, mt));
        } else if ("DELETE".equals(method)) {
            req.delete();
        } else {
            req.get();
        }
        return HTTP.newCall(req.build()).execute();
    }

    static List<CloudBackupModels.RemoteBackupObject> parseListObjectsXml(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(false);

        Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
        NodeList nodes = doc.getElementsByTagName("Contents");
        List<CloudBackupModels.RemoteBackupObject> result = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            Element el = (Element) nodes.item(i);
            String key = childText(el, "Key");
            if (key == null || key.isEmpty() || key.endsWith("/")) continue;
            CloudBackupModels.RemoteBackupObject obj = new CloudBackupModels.RemoteBackupObject();
            obj.setKey(key);
            int slash = key.lastIndexOf('/');
            obj.setName(slash >= 0 ? key.substring(slash + 1) : key);
            String sizeText = childText(el, "Size");
            try { obj.setSize(sizeText == null ? 0L : Long.parseLong(sizeText.trim())); }
            catch (NumberFormatException ignored) { obj.setSize(0L); }
            obj.setLastModified(childText(el, "LastModified"));
            String etag = childText(el, "ETag");
            obj.setEtag(etag == null ? null : etag.replace("\"", ""));
            result.add(obj);
        }
        return result;
    }

    private static String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) return null;
        return list.item(0).getTextContent();
    }

    private static void ensureSuccess(Response response, String prefix) {
        int code = response.code();
        if (code >= 200 && code < 300) return;
        if (code == 401 || code == 403) {
            throw new CloudBackupModels.CloudBackupException("cloud.authFailed",
                    prefix + "（HTTP " + code + "）：Access Key、Secret Key、Region 或桶权限校验未通过");
        }
        if (code == 404) {
            throw new CloudBackupModels.CloudBackupException("cloud.notFound",
                    prefix + "（HTTP 404）：存储桶或目标文件不存在，请检查 Bucket 和 Path-Style 设置");
        }
        if (code >= 300 && code < 400) {
            throw new CloudBackupModels.CloudBackupException("cloud.redirected",
                    prefix + "（HTTP " + code + "）：Endpoint 发生了重定向，请确认 Region 与正确区域 Endpoint");
        }
        throw new CloudBackupModels.CloudBackupException("cloud.httpError", prefix + "（HTTP " + code + "）");
    }

    static String buildCanonicalQuery(Map<String, String> params) {
        if (params == null || params.isEmpty()) return "";
        TreeMap<String, String> sorted = new TreeMap<>(params);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(urlEncode(entry.getKey(), false)).append('=').append(urlEncode(entry.getValue(), false));
        }
        return sb.toString();
    }

    static String urlEncode(String value, boolean keepSlash) {
        if (value == null) return "";
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '-' || ch == '_' || ch == '.' || ch == '~'
                    || (keepSlash && ch == '/')) {
                sb.append((char) ch);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((ch >>> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    private static String formatHostHeader(String scheme, String host, int port) {
        boolean defaultPort = port < 0 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return defaultPort ? formattedHost : (formattedHost + ":" + port);
    }

    private static boolean isIpHost(String host) {
        return host != null && (host.matches("^[0-9.]+$") || host.contains(":"));
    }

    private static String normalizeKey(String key) {
        if (key == null) return "";
        String k = key.trim();
        while (k.startsWith("/")) k = k.substring(1);
        return k;
    }

    private static String requireNonBlank(String value, String code, String msg) {
        if (value == null || value.trim().isEmpty()) throw new CloudBackupModels.CloudBackupException(code, msg);
        return value.trim();
    }

    private static byte[] getSignatureKey(String secret, String dateStamp, String regionName, String serviceName) throws Exception {
        byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, regionName);
        byte[] kService = hmacSha256(kRegion, serviceName);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(bytes));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > maxBytes) {
                throw new CloudBackupModels.CloudBackupException("cloud.limitExceeded", "远端响应超出大小限制");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String safeError(Exception e) {
        String name = e.getClass().getSimpleName();
        return "SocketTimeoutException".equals(name) ? "请求超时"
                : "ConnectException".equals(name) ? "无法建立网络连接"
                : "SSLHandshakeException".equals(name) ? "TLS 证书握手失败" : name;
    }
}
