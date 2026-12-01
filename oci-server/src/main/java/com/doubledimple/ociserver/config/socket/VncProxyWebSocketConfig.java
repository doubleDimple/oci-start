package com.doubledimple.ociserver.config.socket;

import com.doubledimple.ociserver.config.socker.VncProxyWebSocketHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Authenticated same-origin VNC binary WebSocket proxy registration ({@code /ws/vnc/**}).
 */
@Configuration
@EnableWebSocket
public class VncProxyWebSocketConfig implements WebSocketConfigurer {

    private final VncProxyWebSocketHandler vncProxyWebSocketHandler;
    private final WebSocketAuthHandshakeInterceptor authHandshakeInterceptor;

    public VncProxyWebSocketConfig(
            @Qualifier("vncProxyWebSocketHandler") VncProxyWebSocketHandler vncProxyWebSocketHandler,
            WebSocketAuthHandshakeInterceptor authHandshakeInterceptor) {
        this.vncProxyWebSocketHandler = vncProxyWebSocketHandler;
        this.authHandshakeInterceptor = authHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(vncProxyWebSocketHandler, "/ws/vnc/*")
                .addInterceptors(authHandshakeInterceptor)
                .setAllowedOrigins("*");
    }
}
