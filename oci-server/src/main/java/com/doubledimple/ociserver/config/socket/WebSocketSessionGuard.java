package com.doubledimple.ociserver.config.socket;

import cn.dev33.satoken.listener.SaTokenListenerForSimple;
import cn.dev33.satoken.stp.StpUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * Runtime WebSocket & SSE authentication and session-revocation guard.
 *
 * <p>Provides defense-in-depth beyond the HTTP upgrade handshake:</p>
 * <ul>
 *   <li>Verifies every connected {@link WebSocketSession} carries verified handshake attributes
 *       ({@code wsLoginId} and {@code wsTokenValue}).</li>
 *   <li>Re-validates BOTH token existence and {@code active-timeout} (idle expiration) against
 *       Sa-Token on incoming messages and periodic/async pushes.</li>
 *   <li>Listens to Sa-Token {@code doLogout} / {@code doKickout} / {@code doReplaced} events
 *       and immediately closes all active WebSocket connections and managed SSE streams owned by
 *       the revoked token.</li>
 * </ul>
 */
@Slf4j
@Component
public class WebSocketSessionGuard extends SaTokenListenerForSimple {

    public static final CloseStatus UNAUTHORIZED_CLOSE =
            new CloseStatus(CloseStatus.POLICY_VIOLATION.getCode(), "WebSocket session unauthorized or expired");

    private final Map<String, TrackedSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, TrackedStream> activeStreams = new ConcurrentHashMap<>();
    private final BiPredicate<String, String> tokenValidator;

    public WebSocketSessionGuard() {
        this((expectedLoginId, tokenValue) -> {
            if (expectedLoginId == null || expectedLoginId.trim().isEmpty()
                    || tokenValue == null || tokenValue.trim().isEmpty()) {
                return false;
            }
            try {
                Object actualLoginId = StpUtil.getLoginIdByToken(tokenValue);
                if (actualLoginId == null || !expectedLoginId.equals(String.valueOf(actualLoginId))) {
                    return false;
                }
                // Enforce idle active-timeout as well: -1 means disabled/unlimited; <=0 (incl. -2) means expired.
                long activeRemaining = StpUtil.getStpLogic().getTokenActiveTimeoutByToken(tokenValue);
                return activeRemaining == -1L || activeRemaining > 0L;
            } catch (Exception e) {
                return false;
            }
        });
    }

    /** Package-private constructor for unit testing without static Sa-Token runtime. */
    WebSocketSessionGuard(BiPredicate<String, String> tokenValidator) {
        this.tokenValidator = tokenValidator;
    }

    /**
     * Called inside {@code afterConnectionEstablished}. Closes and rejects the session immediately
     * if handshake attributes are missing or the Sa-Token is already invalid.
     */
    public boolean registerAndVerify(WebSocketSession session) {
        if (session == null) {
            return false;
        }
        String loginId = readAttr(session, WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID);
        String tokenValue = readAttr(session, WebSocketAuthHandshakeInterceptor.ATTR_TOKEN_VALUE);
        if (loginId == null || tokenValue == null || !tokenValidator.test(loginId, tokenValue)) {
            log.warn("[WebSocketGuard] 拒绝未携带有效登录态的 WebSocket 连接: sessionId={}", session.getId());
            closeQuietly(session);
            return false;
        }
        activeSessions.put(session.getId(), new TrackedSession(session, loginId, tokenValue));
        return true;
    }

    /**
     * Called before processing client messages or pushing sensitive data (logs, metrics, terminal, rescue).
     * Immediately closes the session if the bound Sa-Token was revoked or expired.
     */
    public boolean verifyActive(WebSocketSession session) {
        if (session == null) {
            return false;
        }
        String loginId = readAttr(session, WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID);
        String tokenValue = readAttr(session, WebSocketAuthHandshakeInterceptor.ATTR_TOKEN_VALUE);
        if (loginId == null || tokenValue == null || !tokenValidator.test(loginId, tokenValue)) {
            log.warn("[WebSocketGuard] 断开已失效/未鉴权的 WebSocket 会话: sessionId={}",
                    session.getId());
            activeSessions.remove(session.getId());
            closeQuietly(session);
            return false;
        }
        return true;
    }

    /**
     * Checks whether the given (loginId, tokenValue) pair is still valid and not idle-expired.
     */
    public boolean verifyTokenActive(String loginId, String tokenValue) {
        if (loginId == null || loginId.trim().isEmpty() || tokenValue == null || tokenValue.trim().isEmpty()) {
            return false;
        }
        return tokenValidator.test(loginId.trim(), tokenValue.trim());
    }

    /**
     * Registers a long-lived HTTP stream (such as an SSE log emitter) so that logout/kickout/replace
     * events immediately invoke {@code onRevoke}.
     */
    public boolean registerManagedStream(String streamId, String loginId, String tokenValue, Runnable onRevoke) {
        if (streamId == null || streamId.trim().isEmpty() || onRevoke == null) {
            return false;
        }
        if (!verifyTokenActive(loginId, tokenValue)) {
            runQuietly(onRevoke);
            return false;
        }
        activeStreams.put(streamId, new TrackedStream(loginId.trim(), tokenValue.trim(), onRevoke));
        return true;
    }

    public void unregisterManagedStream(String streamId) {
        if (streamId != null) {
            activeStreams.remove(streamId);
        }
    }

    public void unregister(WebSocketSession session) {
        if (session != null && session.getId() != null) {
            activeSessions.remove(session.getId());
        }
    }

    public int getTrackedSessionCount() {
        return activeSessions.size();
    }

    public int getTrackedStreamCount() {
        return activeStreams.size();
    }

    @Override
    public void doLogout(String loginType, Object loginId, String tokenValue) {
        revokeByTokenOrLogin(tokenValue, loginId == null ? null : String.valueOf(loginId), "logout");
    }

    @Override
    public void doKickout(String loginType, Object loginId, String tokenValue) {
        revokeByTokenOrLogin(tokenValue, loginId == null ? null : String.valueOf(loginId), "kickout");
    }

    @Override
    public void doReplaced(String loginType, Object loginId, String tokenValue) {
        revokeByTokenOrLogin(tokenValue, loginId == null ? null : String.valueOf(loginId), "replaced");
    }

    void revokeByTokenOrLogin(String tokenValue, String loginId, String reason) {
        int closedSockets = 0;
        for (Map.Entry<String, TrackedSession> entry : activeSessions.entrySet()) {
            TrackedSession tracked = entry.getValue();
            if (matches(tracked.tokenValue, tracked.loginId, tokenValue, loginId)) {
                activeSessions.remove(entry.getKey(), tracked);
                closeQuietly(tracked.session);
                closedSockets++;
            }
        }
        int closedStreams = 0;
        for (Map.Entry<String, TrackedStream> entry : activeStreams.entrySet()) {
            TrackedStream tracked = entry.getValue();
            if (matches(tracked.tokenValue, tracked.loginId, tokenValue, loginId)) {
                activeStreams.remove(entry.getKey(), tracked);
                runQuietly(tracked.onRevoke);
                closedStreams++;
            }
        }
        if (closedSockets > 0 || closedStreams > 0) {
            log.info("[WebSocketGuard] 会话状态变更 ({}) 已强制关闭 {} 个 WebSocket 与 {} 个长连接流",
                    reason, closedSockets, closedStreams);
        }
    }

    private static boolean matches(String trackedToken, String trackedLogin, String tokenValue, String loginId) {
        boolean matchToken = tokenValue != null && !tokenValue.isEmpty()
                && Objects.equals(trackedToken, tokenValue);
        boolean matchLoginOnly = (tokenValue == null || tokenValue.isEmpty())
                && loginId != null && Objects.equals(trackedLogin, loginId);
        return matchToken || matchLoginOnly;
    }

    private static String readAttr(WebSocketSession session, String key) {
        Map<String, Object> attrs = session.getAttributes();
        if (attrs == null) {
            return null;
        }
        Object val = attrs.get(key);
        if (!(val instanceof String)) {
            return null;
        }
        String trimmed = ((String) val).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void closeQuietly(WebSocketSession session) {
        try {
            if (session.isOpen()) {
                synchronized (session) {
                    if (session.isOpen()) {
                        session.close(UNAUTHORIZED_CLOSE);
                    }
                }
            }
        } catch (Exception ignored) {
            // Session may already be closing or closed by container.
        }
    }

    private static void runQuietly(Runnable runnable) {
        try {
            runnable.run();
        } catch (Exception ignored) {
            // Stream may already be completed or closed.
        }
    }

    private static final class TrackedSession {
        final WebSocketSession session;
        final String loginId;
        final String tokenValue;

        TrackedSession(WebSocketSession session, String loginId, String tokenValue) {
            this.session = session;
            this.loginId = loginId;
            this.tokenValue = tokenValue;
        }
    }

    private static final class TrackedStream {
        final String loginId;
        final String tokenValue;
        final Runnable onRevoke;

        TrackedStream(String loginId, String tokenValue, Runnable onRevoke) {
            this.loginId = loginId;
            this.tokenValue = tokenValue;
            this.onRevoke = onRevoke;
        }
    }
}
