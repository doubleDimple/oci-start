package com.doubledimple.ociserver.config.socker;

import com.doubledimple.ociserver.config.socket.WebSocketAuthHandshakeInterceptor;
import com.doubledimple.ociserver.config.socket.WebSocketSessionGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Authenticated same-origin binary WebSocket-to-TCP VNC proxy ({@code /ws/vnc/{vncId}}).
 *
 * <p>Replaces unauthenticated external {@code websockify} ports and open Nginx
 * {@code /websockify/(\d+)} forwarding rules: every connection passes
 * {@link WebSocketAuthHandshakeInterceptor}, verifies ownership against the issuing login session,
 * and bridges strictly to the loopback SSH-forwarded VNC port registered by
 * {@link ConsoleWebSocketHandler}.</p>
 */
@Slf4j
@Component("vncProxyWebSocketHandler")
@Qualifier("vncProxyWebSocketHandler")
public class VncProxyWebSocketHandler extends BinaryWebSocketHandler implements SubProtocolCapable {

    public static final String PATH_PREFIX = "/ws/vnc/";
    private static final String LOOPBACK = "127.0.0.1";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int BUFFER_SIZE = 16384;
    private static final long REVALIDATE_INTERVAL_MS = 10_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired(required = false)
    private WebSocketSessionGuard sessionGuard;

    private final Map<String, VncRoute> routes = new ConcurrentHashMap<>();
    private final Map<String, VncBridge> bridges = new ConcurrentHashMap<>();

    @Override
    public List<String> getSubProtocols() {
        return Collections.singletonList("binary");
    }

    /**
     * Registers a loopback VNC forwarding target scoped to the issuing console session and login ID.
     *
     * @return authenticated same-origin WebSocket path ({@code /ws/vnc/{vncId}})
     */
    public String registerRoute(String consoleSessionId, String ownerLoginId, int localVncPort) {
        if (consoleSessionId == null || consoleSessionId.trim().isEmpty()
                || ownerLoginId == null || ownerLoginId.trim().isEmpty()
                || localVncPort < 1 || localVncPort > 65535) {
            throw new IllegalArgumentException("Invalid VNC route registration");
        }
        // Replace any stale route owned by the same console session
        revokeRoutesForConsoleSession(consoleSessionId);
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String vncId = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        routes.put(vncId, new VncRoute(vncId, consoleSessionId, ownerLoginId.trim(), localVncPort));
        return PATH_PREFIX + vncId;
    }

    /**
     * Revokes all VNC routes and terminates any active VNC bridges belonging to a console session.
     */
    public void revokeRoutesForConsoleSession(String consoleSessionId) {
        if (consoleSessionId == null) {
            return;
        }
        for (Map.Entry<String, VncRoute> entry : routes.entrySet()) {
            if (consoleSessionId.equals(entry.getValue().consoleSessionId)) {
                routes.remove(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<String, VncBridge> entry : bridges.entrySet()) {
            VncBridge bridge = entry.getValue();
            if (consoleSessionId.equals(bridge.consoleSessionId)) {
                closeBridge(bridge, CloseStatus.NORMAL, true);
            }
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (sessionGuard != null && !sessionGuard.registerAndVerify(session)) {
            return;
        }
        String vncId = extractVncId(session.getUri());
        if (vncId == null) {
            if (sessionGuard != null) {
                sessionGuard.unregister(session);
            }
            closeSessionQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        VncRoute route = routes.get(vncId);
        String currentLoginId = readLoginId(session);
        if (route == null || currentLoginId == null || !Objects.equals(route.ownerLoginId, currentLoginId)) {
            log.warn("[VncProxy] 拒绝无效或跨账号的 VNC 代理连接: sessionId={}", session.getId());
            if (sessionGuard != null) {
                sessionGuard.unregister(session);
            }
            closeSessionQuietly(session, WebSocketSessionGuard.UNAUTHORIZED_CLOSE);
            return;
        }

        Socket socket = null;
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout((int) REVALIDATE_INTERVAL_MS);
            socket.connect(new InetSocketAddress(LOOPBACK, route.localVncPort), CONNECT_TIMEOUT_MS);
            VncBridge bridge = new VncBridge(session, route.consoleSessionId, socket);
            bridges.put(session.getId(), bridge);
            startReaderThread(bridge);
            log.info("[VncProxy] 已建立受鉴权的 VNC 代理连接: sessionId={}, port={}", session.getId(), route.localVncPort);
        } catch (Exception e) {
            log.warn("[VncProxy] 连接本地 VNC 转发端口失败: sessionId={}, port={}, err={}",
                    session.getId(), route.localVncPort, e.getMessage());
            closeSocketQuietly(socket);
            if (sessionGuard != null) {
                sessionGuard.unregister(session);
            }
            closeSessionQuietly(session, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        VncBridge bridge = bridges.get(session.getId());
        if (bridge == null || bridge.closed.get()) {
            return;
        }
        if (sessionGuard != null && !sessionGuard.verifyActive(session)) {
            closeBridge(bridge, WebSocketSessionGuard.UNAUTHORIZED_CLOSE, false);
            return;
        }
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);
        try {
            synchronized (bridge.writeLock) {
                if (bridge.closed.get()) {
                    return;
                }
                bridge.outputStream.write(bytes);
                bridge.outputStream.flush();
            }
        } catch (IOException e) {
            closeBridge(bridge, CloseStatus.NORMAL, true);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        VncBridge bridge = bridges.get(session.getId());
        if (bridge != null) {
            closeBridge(bridge, CloseStatus.SERVER_ERROR, true);
        } else {
            if (sessionGuard != null) {
                sessionGuard.unregister(session);
            }
            closeSessionQuietly(session, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        if (sessionGuard != null) {
            sessionGuard.unregister(session);
        }
        VncBridge bridge = bridges.get(session.getId());
        if (bridge != null) {
            closeBridge(bridge, status, false);
        }
    }

    @PreDestroy
    public void destroy() {
        routes.clear();
        for (VncBridge bridge : bridges.values()) {
            closeBridge(bridge, CloseStatus.GOING_AWAY, true);
        }
        bridges.clear();
    }

    private void startReaderThread(VncBridge bridge) {
        Thread reader = new Thread(() -> {
            byte[] buffer = new byte[BUFFER_SIZE];
            long lastVerifiedAt = System.currentTimeMillis();
            try {
                while (!bridge.closed.get()) {
                    int read;
                    try {
                        read = bridge.inputStream.read(buffer);
                    } catch (SocketTimeoutException timeout) {
                        // Even when the VNC display is idle, periodically enforce session expiration.
                        lastVerifiedAt = System.currentTimeMillis();
                        if (sessionGuard != null && !sessionGuard.verifyActive(bridge.session)) {
                            closeBridge(bridge, WebSocketSessionGuard.UNAUTHORIZED_CLOSE, false);
                            return;
                        }
                        continue;
                    }
                    if (read == -1) {
                        break;
                    }
                    if (read == 0) {
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (sessionGuard != null && now - lastVerifiedAt >= REVALIDATE_INTERVAL_MS) {
                        lastVerifiedAt = now;
                        if (!sessionGuard.verifyActive(bridge.session)) {
                            closeBridge(bridge, WebSocketSessionGuard.UNAUTHORIZED_CLOSE, false);
                            return;
                        }
                    }
                    byte[] copy = new byte[read];
                    System.arraycopy(buffer, 0, copy, 0, read);
                    synchronized (bridge.session) {
                        if (!bridge.session.isOpen() || bridge.closed.get()) {
                            break;
                        }
                        bridge.session.sendMessage(new BinaryMessage(copy));
                    }
                }
            } catch (Exception ignored) {
                // Socket or WebSocket closed normally or aborted.
            } finally {
                closeBridge(bridge, CloseStatus.NORMAL, true);
            }
        }, "vnc-proxy-read-" + bridge.session.getId());
        reader.setDaemon(true);
        reader.start();
    }

    private void closeBridge(VncBridge bridge, CloseStatus status, boolean closeWebSocket) {
        if (!bridge.closed.compareAndSet(false, true)) {
            return;
        }
        bridges.remove(bridge.session.getId(), bridge);
        if (sessionGuard != null) {
            sessionGuard.unregister(bridge.session);
        }
        closeSocketQuietly(bridge.socket);
        if (closeWebSocket) {
            closeSessionQuietly(bridge.session, status);
        }
    }

    static String extractVncId(URI uri) {
        if (uri == null || uri.getPath() == null) {
            return null;
        }
        String path = uri.getPath();
        if (!path.startsWith(PATH_PREFIX)) {
            return null;
        }
        String candidate = path.substring(PATH_PREFIX.length());
        if (!candidate.matches("[A-Za-z0-9_-]{32,64}")) {
            return null;
        }
        return candidate;
    }

    private static String readLoginId(WebSocketSession session) {
        if (session == null || session.getAttributes() == null) {
            return null;
        }
        Object value = session.getAttributes().get(WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID);
        return value instanceof String ? ((String) value).trim() : null;
    }

    private static void closeSocketQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeSessionQuietly(WebSocketSession session, CloseStatus status) {
        if (session == null) {
            return;
        }
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.close(status != null ? status : CloseStatus.NORMAL);
                }
            }
        } catch (Exception ignored) {
        }
    }

    int getRouteCount() {
        return routes.size();
    }

    private static final class VncRoute {
        final String vncId;
        final String consoleSessionId;
        final String ownerLoginId;
        final int localVncPort;

        VncRoute(String vncId, String consoleSessionId, String ownerLoginId, int localVncPort) {
            this.vncId = vncId;
            this.consoleSessionId = consoleSessionId;
            this.ownerLoginId = ownerLoginId;
            this.localVncPort = localVncPort;
        }
    }

    private static final class VncBridge {
        final WebSocketSession session;
        final String consoleSessionId;
        final Socket socket;
        final InputStream inputStream;
        final OutputStream outputStream;
        final Object writeLock = new Object();
        final AtomicBoolean closed = new AtomicBoolean(false);

        VncBridge(WebSocketSession session, String consoleSessionId, Socket socket) throws IOException {
            this.session = session;
            this.consoleSessionId = consoleSessionId;
            this.socket = socket;
            this.inputStream = socket.getInputStream();
            this.outputStream = socket.getOutputStream();
        }
    }
}
