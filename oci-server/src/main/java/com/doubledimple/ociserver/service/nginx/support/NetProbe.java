package com.doubledimple.ociserver.service.nginx.support;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 连通性探测：TCP connect、上游 HTTP 状态码、带 Host/SNI 的本机回源自检。
 * trust-all 仅用于这些探测请求，不影响全局 SSL 设置。
 */
public final class NetProbe {

    private NetProbe() {
    }

    public static Map<String, Object> tcp(String host, int port, int timeoutMs) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            r.put("reachable", true);
            r.put("latencyMs", (System.nanoTime() - start) / 1000000L);
            r.put("error", null);
        } catch (Exception e) {
            r.put("reachable", false);
            r.put("latencyMs", null);
            r.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return r;
    }

    /** 访问上游 URL 返回 HTTP 状态码（不跟随跳转）；失败抛异常 */
    public static int httpStatus(String url, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        if (conn instanceof HttpsURLConnection) {
            HttpsURLConnection https = (HttpsURLConnection) conn;
            https.setSSLSocketFactory(trustAllContext().getSocketFactory());
            https.setHostnameVerifier(new HostnameVerifier() {
                @Override
                public boolean verify(String s, javax.net.ssl.SSLSession sslSession) {
                    return true;
                }
            });
        }
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "oci-start-probe");
        try {
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 直连 connectHost:port，按 hostHeader 发送 HEAD（https 时设置 SNI），返回状态码
     */
    public static int rawHttpStatus(String connectHost, int port, boolean https, String hostHeader, int timeoutMs)
            throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(connectHost, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            Socket io = socket;
            if (https) {
                SSLSocket ssl = (SSLSocket) trustAllContext().getSocketFactory()
                        .createSocket(socket, connectHost, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setServerNames(Collections.singletonList(new SNIHostName(hostHeader)));
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                io = ssl;
            }
            OutputStream out = io.getOutputStream();
            String request = "HEAD / HTTP/1.1\r\nHost: " + hostHeader + "\r\nUser-Agent: oci-start-probe\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(io.getInputStream(), StandardCharsets.US_ASCII));
            String status = reader.readLine();
            if (status == null || !status.startsWith("HTTP/")) {
                throw new IllegalStateException("无效的 HTTP 响应: " + status);
            }
            String[] parts = status.split(" ");
            return Integer.parseInt(parts[1]);
        } finally {
            try {
                socket.close();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    private static SSLContext trustAllContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new java.security.SecureRandom());
        return ctx;
    }
}
