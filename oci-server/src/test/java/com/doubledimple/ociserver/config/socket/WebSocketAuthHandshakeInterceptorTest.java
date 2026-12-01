package com.doubledimple.ociserver.config.socket;

import cn.dev33.satoken.exception.NotLoginException;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.socker.AiChatWebSocketHandler;
import com.doubledimple.ociserver.config.socker.ConsoleWebSocketHandler;
import com.doubledimple.ociserver.config.socker.LogWebSocketHandler;
import com.doubledimple.ociserver.config.socker.MonitorWebSocketHandler;
import com.doubledimple.ociserver.config.socker.RescueWebSocketHandler;
import com.doubledimple.ociserver.config.socker.SshWebSocketHandler;
import com.doubledimple.ociserver.config.socker.VncProxyWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketAuthHandshakeInterceptorTest {

    @Test
    void rejectsUnauthenticatedHandshakeWith401() {
        WebSocketAuthHandshakeInterceptor interceptor = new WebSocketAuthHandshakeInterceptor(() -> {
            throw NotLoginException.newInstance("login", NotLoginException.NOT_TOKEN, "not logged in", null);
        });

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/log/ws");
        req.addHeader("Host", "203.0.113.10:9856");
        req.addHeader("Origin", "http://203.0.113.10:9856");
        MockHttpServletResponse res = new MockHttpServletResponse();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                mock(WebSocketHandler.class),
                new HashMap<>());

        assertFalse(allowed);
        assertEquals(401, res.getStatus());
    }

    @Test
    void allowsAuthenticatedSameOriginReverseProxyLocalDevAndNativeClients() {
        WebSocketAuthHandshakeInterceptor interceptor = new WebSocketAuthHandshakeInterceptor(() -> "mouboss");

        // 1. Direct IP:port
        MockHttpServletRequest direct = new MockHttpServletRequest("GET", "/log/ws");
        direct.addHeader("Host", "203.0.113.10:9856");
        direct.addHeader("Origin", "http://203.0.113.10:9856");
        Map<String, Object> attrs = new HashMap<>();
        assertTrue(interceptor.beforeHandshake(
                new ServletServerHttpRequest(direct),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class),
                attrs));
        assertEquals("mouboss", attrs.get(WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID));
        assertEquals("test-token-mouboss", attrs.get(WebSocketAuthHandshakeInterceptor.ATTR_TOKEN_VALUE));

        // 2. Nginx HTTPS reverse proxy
        MockHttpServletRequest proxied = new MockHttpServletRequest("GET", "/ws/ssh");
        proxied.addHeader("Host", "panel.example.com");
        proxied.addHeader("Origin", "https://panel.example.com");
        assertTrue(interceptor.beforeHandshake(
                new ServletServerHttpRequest(proxied),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class),
                new HashMap<>()));

        // 3. Vite local dev proxy (loopback -> loopback)
        MockHttpServletRequest vite = new MockHttpServletRequest("GET", "/ws/aiChat");
        vite.addHeader("Host", "127.0.0.1:9856");
        vite.addHeader("Origin", "http://localhost:5173");
        assertTrue(interceptor.beforeHandshake(
                new ServletServerHttpRequest(vite),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class),
                new HashMap<>()));

        // 4. Native desktop client (no Origin header, already passed Sa-Token Cookie check)
        MockHttpServletRequest nativeClient = new MockHttpServletRequest("GET", "/ws/console");
        nativeClient.addHeader("Host", "203.0.113.10:9856");
        assertTrue(interceptor.beforeHandshake(
                new ServletServerHttpRequest(nativeClient),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class),
                new HashMap<>()));
    }

    @Test
    void rejectsCrossSiteWebSocketHijackingWith403() {
        WebSocketAuthHandshakeInterceptor interceptor = new WebSocketAuthHandshakeInterceptor(() -> "mouboss");

        for (String[] pair : new String[][]{
                {"203.0.113.10:9856", "https://evil.example"},
                {"127.0.0.1:9856", "https://evil.example"},
                {"203.0.113.10:9856", "http://203.0.113.10:8080"},
                {"panel.example.com", "https://panel.example.com.evil.com"}
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/ssh");
            req.addHeader("Host", pair[0]);
            req.addHeader("Origin", pair[1]);
            MockHttpServletResponse res = new MockHttpServletResponse();

            boolean allowed = interceptor.beforeHandshake(
                    new ServletServerHttpRequest(req),
                    new ServletServerHttpResponse(res),
                    mock(WebSocketHandler.class),
                    new HashMap<>());

            assertFalse(allowed, "Expected 403 for Host=" + pair[0] + " Origin=" + pair[1]);
            assertEquals(403, res.getStatus());
        }
    }

    @Test
    void allSixWebSocketConfigsRegisterTheAuthHandshakeInterceptor() {
        WebSocketAuthHandshakeInterceptor interceptor = new WebSocketAuthHandshakeInterceptor(() -> "mouboss");

        MonitorWebSocketConfig monitorConfig = new MonitorWebSocketConfig();
        ReflectionTestUtils.setField(monitorConfig, "monitorWebSocketHandler", mock(MonitorWebSocketHandler.class));
        ReflectionTestUtils.setField(monitorConfig, "authHandshakeInterceptor", interceptor);

        List<WebSocketConfigurer> configs = Arrays.asList(
                new LogWebSocketConfig(mock(LogWebSocketHandler.class), interceptor),
                new SshWebSocketConfig(mock(SshWebSocketHandler.class), interceptor),
                new ConsoleWebSocketConfig(mock(ConsoleWebSocketHandler.class), interceptor),
                new RescueWebSocketConfig(mock(RescueWebSocketHandler.class), interceptor),
                new AiChatWebSocketConfig(mock(AiChatWebSocketHandler.class), interceptor),
                new VncProxyWebSocketConfig(mock(VncProxyWebSocketHandler.class), interceptor),
                monitorConfig
        );

        for (WebSocketConfigurer config : configs) {
            WebSocketHandlerRegistry registry = mock(WebSocketHandlerRegistry.class);
            WebSocketHandlerRegistration registration = mock(WebSocketHandlerRegistration.class);
            when(registry.addHandler(any(WebSocketHandler.class), anyString())).thenReturn(registration);
            when(registration.addInterceptors(any())).thenReturn(registration);
            when(registration.setAllowedOrigins(any())).thenReturn(registration);

            config.registerWebSocketHandlers(registry);

            verify(registration).addInterceptors(interceptor);
        }
    }

    @Test
    void rejectsBannedIpAndQueryStringTokenAtHandshake() {
        WebSocketAuthHandshakeInterceptor bannedInterceptor = new WebSocketAuthHandshakeInterceptor(
                () -> new WebSocketAuthHandshakeInterceptor.AuthenticatedPrincipal("mouboss", "tok-1"),
                ip -> { throw new IpBannedException("IP banned"); }
        );
        MockHttpServletRequest bannedReq = new MockHttpServletRequest("GET", "/ws/ssh");
        bannedReq.addHeader("Host", "203.0.113.10:9856");
        bannedReq.addHeader("Origin", "http://203.0.113.10:9856");
        MockHttpServletResponse bannedRes = new MockHttpServletResponse();
        assertFalse(bannedInterceptor.beforeHandshake(
                new ServletServerHttpRequest(bannedReq),
                new ServletServerHttpResponse(bannedRes),
                mock(WebSocketHandler.class),
                new HashMap<>()));
        assertEquals(403, bannedRes.getStatus());

        WebSocketAuthHandshakeInterceptor queryInterceptor = new WebSocketAuthHandshakeInterceptor(() -> "mouboss");
        MockHttpServletRequest queryReq = new MockHttpServletRequest("GET", "/ws/ssh");
        queryReq.setQueryString("satoken=leaked-token-in-url");
        queryReq.addHeader("Host", "203.0.113.10:9856");
        queryReq.addHeader("Origin", "http://203.0.113.10:9856");
        MockHttpServletResponse queryRes = new MockHttpServletResponse();
        assertFalse(queryInterceptor.beforeHandshake(
                new ServletServerHttpRequest(queryReq),
                new ServletServerHttpResponse(queryRes),
                mock(WebSocketHandler.class),
                new HashMap<>()));
        assertEquals(401, queryRes.getStatus());
    }

    @Test
    void sessionGuardRejectsUnauthenticatedSessionsAndClosesActiveSocketsOnLogoutOrExpiry() throws Exception {
        final boolean[] tokenAlive = {true};
        WebSocketSessionGuard guard = new WebSocketSessionGuard((login, token) ->
                tokenAlive[0] && "mouboss".equals(login) && "tok-live".equals(token));

        // 1. Session without verified handshake attributes is rejected and closed immediately
        WebSocketSession unauth = mock(WebSocketSession.class);
        when(unauth.getId()).thenReturn("s-unauth");
        when(unauth.isOpen()).thenReturn(true);
        when(unauth.getAttributes()).thenReturn(new HashMap<>());
        assertFalse(guard.registerAndVerify(unauth));
        verify(unauth).close(WebSocketSessionGuard.UNAUTHORIZED_CLOSE);
        assertEquals(0, guard.getTrackedSessionCount());

        // 2. Valid session registers cleanly and stays active while token is alive
        Map<String, Object> validAttrs = new HashMap<>();
        validAttrs.put(WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID, "mouboss");
        validAttrs.put(WebSocketAuthHandshakeInterceptor.ATTR_TOKEN_VALUE, "tok-live");
        WebSocketSession valid = mock(WebSocketSession.class);
        when(valid.getId()).thenReturn("s-valid");
        when(valid.isOpen()).thenReturn(true);
        when(valid.getAttributes()).thenReturn(validAttrs);
        assertTrue(guard.registerAndVerify(valid));
        assertTrue(guard.verifyActive(valid));
        assertEquals(1, guard.getTrackedSessionCount());

        // 3. Sa-Token logout event immediately closes tracked WebSocket session
        guard.doLogout("login", "mouboss", "tok-live");
        verify(valid).close(WebSocketSessionGuard.UNAUTHORIZED_CLOSE);
        assertEquals(0, guard.getTrackedSessionCount());

        // 4. Token expiry detected on verifyActive closes session
        WebSocketSession expiring = mock(WebSocketSession.class);
        when(expiring.getId()).thenReturn("s-expiring");
        when(expiring.isOpen()).thenReturn(true);
        when(expiring.getAttributes()).thenReturn(validAttrs);
        assertTrue(guard.registerAndVerify(expiring));
        tokenAlive[0] = false;
        assertFalse(guard.verifyActive(expiring));
        verify(expiring).close(any(CloseStatus.class));
        assertEquals(0, guard.getTrackedSessionCount());

        // 5. Managed SSE streams also terminate immediately upon Sa-Token logout
        tokenAlive[0] = true;
        final boolean[] streamClosed = {false};
        assertTrue(guard.registerManagedStream("sse-1", "mouboss", "tok-live", () -> streamClosed[0] = true));
        assertEquals(1, guard.getTrackedStreamCount());
        guard.doLogout("login", "mouboss", "tok-live");
        assertTrue(streamClosed[0]);
        assertEquals(0, guard.getTrackedStreamCount());
    }

    @Test
    void vncProxyRejectsCrossAccountAndUnknownRoutesAndRevokesOnConsoleClose() throws Exception {
        WebSocketSessionGuard guard = new WebSocketSessionGuard((login, token) -> true);
        VncProxyWebSocketHandler handler = new VncProxyWebSocketHandler();
        ReflectionTestUtils.setField(handler, "sessionGuard", guard);

        String vncPath = handler.registerRoute("console-1", "owner-user", 5900);
        assertTrue(vncPath.startsWith("/ws/vnc/"));

        // Different authenticated user cannot attach to owner's VNC route
        WebSocketSession intruder = mock(WebSocketSession.class);
        Map<String, Object> intruderAttrs = new HashMap<>();
        intruderAttrs.put(WebSocketAuthHandshakeInterceptor.ATTR_LOGIN_ID, "other-user");
        intruderAttrs.put(WebSocketAuthHandshakeInterceptor.ATTR_TOKEN_VALUE, "tok-other");
        when(intruder.getId()).thenReturn("ws-intruder");
        when(intruder.isOpen()).thenReturn(true);
        when(intruder.getAttributes()).thenReturn(intruderAttrs);
        when(intruder.getUri()).thenReturn(java.net.URI.create("wss://panel.example.com" + vncPath));

        handler.afterConnectionEstablished(intruder);
        verify(intruder).close(WebSocketSessionGuard.UNAUTHORIZED_CLOSE);

        handler.revokeRoutesForConsoleSession("console-1");
        assertEquals(0, (int) ReflectionTestUtils.invokeMethod(handler, "getRouteCount"));
    }
}
