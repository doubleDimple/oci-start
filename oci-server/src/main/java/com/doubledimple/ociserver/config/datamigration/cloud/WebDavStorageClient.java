package com.doubledimple.ociserver.config.datamigration.cloud;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight WebDAV client (OkHttp + Basic Auth) supporting Nutstore, Nextcloud, Alist/OpenList, Synology NAS, etc.
 */
public class WebDavStorageClient implements BackupStorageClient {
    private static final MediaType XML_MEDIA = MediaType.parse("application/xml; charset=utf-8");
    private static final String PROPFIND_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getcontentlength/><d:getlastmodified/><d:getetag/><d:resourcetype/></d:prop></d:propfind>";
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    private final URI baseEndpoint;
    private final String authHeader;
    private final String rootSubPath;
    private final boolean allowPrivateNetwork;

    public WebDavStorageClient(CloudBackupModels.StorageProfile profile) {
        this.allowPrivateNetwork = profile.isAllowPrivateNetwork();
        this.baseEndpoint = CloudEndpointGuard.validateAndNormalize(profile.getEndpoint(), this.allowPrivateNetwork);
        String user = profile.getAccessKey() == null ? "" : profile.getAccessKey().trim();
        String pass = profile.getSecretKey() == null ? "" : profile.getSecretKey();
        if (user.isEmpty() || pass.isEmpty()) {
            throw new CloudBackupModels.CloudBackupException("cloud.invalidCredentials", "WebDAV 用户名与密码不能为空");
        }
        this.authHeader = Credentials.basic(user, pass, StandardCharsets.UTF_8);
        String bucket = profile.getBucket() == null ? "" : profile.getBucket().trim();
        while (bucket.startsWith("/")) bucket = bucket.substring(1);
        while (bucket.endsWith("/")) bucket = bucket.substring(0, bucket.length() - 1);
        this.rootSubPath = bucket;
    }

    @Override
    public void testConnection() {
        String targetUrl = buildUrl("", true);
        Request req = new Request.Builder()
                .url(targetUrl)
                .header("Authorization", authHeader)
                .header("Depth", "0")
                .method("PROPFIND", RequestBody.create(PROPFIND_BODY.getBytes(StandardCharsets.UTF_8), XML_MEDIA))
                .build();
        try (Response res = execute(req)) {
            if (res.code() == 207 || (res.code() >= 200 && res.code() < 300)) return;
            ensureSuccess(res, "WebDAV 连接测试失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.connectionFailed", "连接 WebDAV 失败: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public void putObject(String key, byte[] data, String contentType) {
        String cleanKey = normalizeKey(key);
        ensureParentCollections(cleanKey);
        Request req = new Request.Builder()
                .url(buildUrl(cleanKey, false))
                .header("Authorization", authHeader)
                .put(RequestBody.create(data, MediaType.parse(contentType == null ? "application/octet-stream" : contentType)))
                .build();
        try (Response res = execute(req)) {
            ensureSuccess(res, "上传备份到 WebDAV 失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.uploadFailed", "上传备份到 WebDAV 失败: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public byte[] getObject(String key, int maxBytes) {
        Request req = new Request.Builder()
                .url(buildUrl(normalizeKey(key), false))
                .header("Authorization", authHeader)
                .get()
                .build();
        try (Response res = execute(req)) {
            ensureSuccess(res, "从 WebDAV 下载备份失败");
            ResponseBody body = res.body();
            if (body == null) throw new CloudBackupModels.CloudBackupException("cloud.downloadFailed", "WebDAV 返回空内容");
            if (body.contentLength() > maxBytes) {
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
            throw new CloudBackupModels.CloudBackupException("cloud.downloadFailed", "从 WebDAV 下载备份失败: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public List<CloudBackupModels.RemoteBackupObject> listObjects(String prefix) {
        String cleanPrefix = normalizeKey(prefix);
        String dirUrl = buildUrl(cleanPrefix, true);
        Request req = new Request.Builder()
                .url(dirUrl)
                .header("Authorization", authHeader)
                .header("Depth", "1")
                .method("PROPFIND", RequestBody.create(PROPFIND_BODY.getBytes(StandardCharsets.UTF_8), XML_MEDIA))
                .build();
        try (Response res = execute(req)) {
            if (res.code() == 404) return Collections.emptyList();
            if (res.code() != 207) ensureSuccess(res, "列出 WebDAV 备份失败");
            ResponseBody body = res.body();
            if (body == null) return Collections.emptyList();
            byte[] xml = readBounded(body.byteStream(), 2 * 1024 * 1024);
            return parsePropfindXml(xml, cleanPrefix);
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.listFailed", "列出 WebDAV 备份失败: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public void deleteObject(String key) {
        Request req = new Request.Builder()
                .url(buildUrl(normalizeKey(key), false))
                .header("Authorization", authHeader)
                .delete()
                .build();
        try (Response res = execute(req)) {
            if (res.code() == 404) return;
            ensureSuccess(res, "删除 WebDAV 备份失败");
        } catch (CloudBackupModels.CloudBackupException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudBackupModels.CloudBackupException("cloud.deleteFailed", "删除 WebDAV 备份失败: " + e.getClass().getSimpleName());
        }
    }

    private void ensureParentCollections(String cleanKey) {
        int lastSlash = cleanKey.lastIndexOf('/');
        if (lastSlash <= 0) return;
        String[] parts = cleanKey.substring(0, lastSlash).split("/");
        StringBuilder acc = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (acc.length() > 0) acc.append('/');
            acc.append(part);
            Request mkcol = new Request.Builder()
                    .url(buildUrl(acc.toString(), true))
                    .header("Authorization", authHeader)
                    .method("MKCOL", RequestBody.create(new byte[0], null))
                    .build();
            try (Response res = execute(mkcol)) {
                // 201 Created, 405 Method Not Allowed (already exists), 301/409 ignored on existing dirs
            } catch (Exception ignored) { /* Put will surface actual connectivity errors. */ }
        }
    }

    private Response execute(Request request) throws Exception {
        CloudEndpointGuard.checkHost(baseEndpoint.getHost(), allowPrivateNetwork);
        return HTTP.newCall(request).execute();
    }

    private String buildUrl(String relativePath, boolean trailingSlash) {
        StringBuilder path = new StringBuilder();
        String basePath = baseEndpoint.getRawPath();
        if (basePath != null && !basePath.isEmpty()) {
            path.append(basePath);
            while (path.length() > 0 && path.charAt(path.length() - 1) == '/') {
                path.setLength(path.length() - 1);
            }
        }
        if (!rootSubPath.isEmpty()) {
            path.append('/').append(S3CompatibleStorageClient.urlEncode(rootSubPath, true));
        }
        if (relativePath != null && !relativePath.isEmpty()) {
            String rel = relativePath;
            while (rel.startsWith("/")) rel = rel.substring(1);
            while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
            if (!rel.isEmpty()) {
                path.append('/').append(S3CompatibleStorageClient.urlEncode(rel, true));
            }
        }
        if (trailingSlash) path.append('/');
        else if (path.length() == 0) path.append('/');
        int port = baseEndpoint.getPort();
        String host = baseEndpoint.getHost();
        String scheme = baseEndpoint.getScheme();
        boolean defaultPort = port < 0 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return scheme + "://" + (defaultPort ? formattedHost : (formattedHost + ":" + port)) + path;
    }

    private List<CloudBackupModels.RemoteBackupObject> parsePropfindXml(byte[] xml, String cleanPrefix) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(true);

        Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        NodeList responses = doc.getElementsByTagNameNS("*", "response");
        List<CloudBackupModels.RemoteBackupObject> items = new ArrayList<>();
        String normalizedPrefix = cleanPrefix.isEmpty() ? "" : (cleanPrefix.endsWith("/") ? cleanPrefix : cleanPrefix + "/");
        for (int i = 0; i < responses.getLength(); i++) {
            Element resp = (Element) responses.item(i);
            String href = firstLocalText(resp, "href");
            if (href == null || href.trim().isEmpty()) continue;
            if (hasCollectionResourceType(resp) || href.endsWith("/")) continue;
            String decoded = URLDecoder.decode(href.trim(), "UTF-8");
            int lastSlash = decoded.lastIndexOf('/');
            String name = lastSlash >= 0 ? decoded.substring(lastSlash + 1) : decoded;
            if (name.isEmpty()) continue;
            CloudBackupModels.RemoteBackupObject obj = new CloudBackupModels.RemoteBackupObject();
            obj.setName(name);
            obj.setKey(normalizedPrefix + name);
            String len = firstLocalText(resp, "getcontentlength");
            try { obj.setSize(len == null ? 0L : Long.parseLong(len.trim())); }
            catch (NumberFormatException ignored) { obj.setSize(0L); }
            obj.setLastModified(firstLocalText(resp, "getlastmodified"));
            String etag = firstLocalText(resp, "getetag");
            obj.setEtag(etag == null ? null : etag.replace("\"", ""));
            items.add(obj);
        }
        return items;
    }

    private static boolean hasCollectionResourceType(Element resp) {
        NodeList types = resp.getElementsByTagNameNS("*", "resourcetype");
        for (int i = 0; i < types.getLength(); i++) {
            NodeList children = types.item(i).getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                Node child = children.item(j);
                if (child.getNodeType() == Node.ELEMENT_NODE && "collection".equalsIgnoreCase(child.getLocalName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String firstLocalText(Element parent, String localName) {
        NodeList nodes = parent.getElementsByTagNameNS("*", localName);
        if (nodes.getLength() == 0) return null;
        return nodes.item(0).getTextContent();
    }

    private static void ensureSuccess(Response res, String prefix) {
        int code = res.code();
        if (code >= 200 && code < 300) return;
        if (code == 401 || code == 403) {
            throw new CloudBackupModels.CloudBackupException("cloud.authFailed", prefix + "（HTTP " + code + "）：用户名或密码无效");
        }
        if (code == 404) {
            throw new CloudBackupModels.CloudBackupException("cloud.notFound", prefix + "（HTTP 404）：目标路径或文件不存在");
        }
        throw new CloudBackupModels.CloudBackupException("cloud.httpError", prefix + "（HTTP " + code + "）");
    }

    private static String normalizeKey(String key) {
        if (key == null) return "";
        String k = key.trim();
        while (k.startsWith("/")) k = k.substring(1);
        return k;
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
}
