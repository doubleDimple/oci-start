package com.doubledimple.ociserver.config.socket;

import com.doubledimple.ociserver.config.socker.SshWebSocketHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * @version 1.0.0
 * @ClassName LogWebSocketConfig
 * @Description TODO
 * @Author doubleDimple
 * @Date 2024-11-18 09:18
 */
@Configuration
@EnableWebSocket
public class SshWebSocketConfig implements WebSocketConfigurer {

    private final SshWebSocketHandler sshWebSocketHandler;
    private final WebSocketAuthHandshakeInterceptor authHandshakeInterceptor;

    public SshWebSocketConfig(
            @Qualifier("sshWebSocketHandler") SshWebSocketHandler sshWebSocketHandler,
            WebSocketAuthHandshakeInterceptor authHandshakeInterceptor) {
        this.sshWebSocketHandler = sshWebSocketHandler;
        this.authHandshakeInterceptor = authHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {

        // 添加SSH WebSocket处理器（需登录态与同源校验）
        registry.addHandler(sshWebSocketHandler, "/ws/ssh")
                .addInterceptors(authHandshakeInterceptor)
                .setAllowedOrigins("*");
    }
}
