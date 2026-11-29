package com.doubledimple.ociserver.config.socket;

import cn.dev33.satoken.exception.NotLoginException;
import com.doubledimple.ociserver.config.socker.AiChatWebSocketHandler;
import com.doubledimple.ociserver.config.socker.ConsoleWebSocketHandler;
import com.doubledimple.ociserver.config.socker.LogWebSocketHandler;
import com.doubledimple.ociserver.config.socker.MonitorWebSocketHandler;
import com.doubledimple.ociserver.config.socker.RescueWebSocketHandler;
import com.doubledimple.ociserver.config.socker.SshWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketHandler;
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
}
