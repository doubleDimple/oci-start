package com.doubledimple.ociserver.config.socket;

import com.doubledimple.ociserver.config.socker.ConsoleWebSocketHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Oracle Cloud 控制台连接 WebSocket 配置
 *
 * @author doubleDimple
 * @date 2025-05-24
 */
@Configuration
@EnableWebSocket
public class ConsoleWebSocketConfig implements WebSocketConfigurer {

    private final ConsoleWebSocketHandler consoleWebSocketHandler;
    private final WebSocketAuthHandshakeInterceptor authHandshakeInterceptor;

    public ConsoleWebSocketConfig(
            @Qualifier("consoleWebSocketHandler") ConsoleWebSocketHandler consoleWebSocketHandler,
            WebSocketAuthHandshakeInterceptor authHandshakeInterceptor) {
        this.consoleWebSocketHandler = consoleWebSocketHandler;
        this.authHandshakeInterceptor = authHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // 添加控制台 WebSocket处理器（需登录态与同源校验）
        registry.addHandler(consoleWebSocketHandler, "/ws/console")
                .addInterceptors(authHandshakeInterceptor)
                .setAllowedOrigins("*");
    }
}
