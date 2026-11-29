package com.doubledimple.ociserver.config.security;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.config.security.IpWhitelistService.WhitelistEntry;
import com.doubledimple.ociserver.vault.VaultSealedGateServer;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real TCP socket integration tests verifying that {@link IpWhitelistStealthValve} on Embedded Tomcat
 * and {@link VaultSealedGateServer} emit ZERO bytes and immediately close the connection for
 * non-whitelisted IPs across every path (console, login, monitor agents, Open API).
 */
class IpWhitelistStealthValveTest {

    @TempDir
    Path tempDir;

    @Test
    void tomcatValveSilentlyDropsUnauthorizedIpsWithZeroBytesAndAllowsWhitelistedIps() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        SystemKVStoreRepository repo = mock(SystemKVStoreRepository.class);
        when(repo.findByKey(IpWhitelistService.CONFIG_KEY)).thenAnswer(inv -> Optional.ofNullable(store.get()));
        when(repo.save(any(SystemKVStore.class))).thenAnswer(inv -> {
            SystemKVStore entity = inv.getArgument(0);
            store.set(entity);
            return entity;
        });

        IpWhitelistService whitelistService = new IpWhitelistService(
                repo, false, tempDir.resolve(IpWhitelistService.MIRROR_FILE_NAME));
        // Trust localhost as reverse proxy so we can simulate distinct public client IPs over loopback sockets
        ClientIpResolver resolver = new ClientIpResolver("127.0.0.1/32,::1/128");

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(tempDir.resolve("tomcat-base").toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        tomcat.getEngine().getPipeline().addValve(new IpWhitelistStealthValve(whitelistService, resolver));

        Context ctx = tomcat.addContext("", tempDir.toFile().getAbsolutePath());
        Tomcat.addServlet(ctx, "ok", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                resp.setStatus(200);
                resp.setContentType("text/plain");
                resp.getWriter().write("OK:" + req.getRequestURI());
            }
        });
        ctx.addServletMappingDecoded("/*", "ok");

        tomcat.start();
        try {
            int port = tomcat.getConnector().getLocalPort();

            // 1. Disabled -> everyone allowed
            String before = sendRawHttp(port, "/login", "198.51.100.55");
            assertThat(before).startsWith("HTTP/1.1 200").contains("OK:/login");

            // 2. Enable whitelist allowing ONLY 203.0.113.10
            whitelistService.saveConfig(
                    true,
                    false,
                    Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "Admin", null)),
                    "203.0.113.10");

            // Whitelisted IP receives normal HTTP 200 response
            String allowed = sendRawHttp(port, "/login", "203.0.113.10");
            assertThat(allowed).startsWith("HTTP/1.1 200").contains("OK:/login");

            // Non-whitelisted IP receives ZERO bytes (stealth TCP close) on every path
            for (String path : new String[]{
                    "/",
                    "/login",
                    "/api/monitor/report",
                    "/api/network-quality/agent/poll",
                    "/oci-start/open-api/v1/models",
                    "/does-not-exist"
            }) {
                String blocked = sendRawHttp(port, path, "198.51.100.55");
                assertThat(blocked)
                        .as("Unauthorized IP accessing %s must receive 0 bytes (stealth close)", path)
                        .isEmpty();
            }

            // 3. Disable whitelist -> immediate recovery without restart
            whitelistService.saveConfig(
                    false,
                    true,
                    Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "Admin", null)),
                    "198.51.100.55");
            String afterDisable = sendRawHttp(port, "/login", "198.51.100.55");
            assertThat(afterDisable).startsWith("HTTP/1.1 200").contains("OK:/login");
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void vaultSealedGateServerHonorsIpWhitelistMirrorWithZeroByteDrop() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        SystemKVStoreRepository repo = mock(SystemKVStoreRepository.class);
        when(repo.findByKey(IpWhitelistService.CONFIG_KEY)).thenAnswer(inv -> Optional.ofNullable(store.get()));
        when(repo.save(any(SystemKVStore.class))).thenAnswer(inv -> {
            SystemKVStore entity = inv.getArgument(0);
            store.set(entity);
            return entity;
        });

        IpWhitelistService whitelistService = new IpWhitelistService(
                repo, false, tempDir.resolve(IpWhitelistService.MIRROR_FILE_NAME));
        whitelistService.saveConfig(
                true,
                false,
                Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "Admin", null)),
                "203.0.113.10");

        int port = findFreePort();
        VaultSealedGateServer gate = new VaultSealedGateServer(port, tempDir, "127.0.0.1/32,::1/128", false);
        Thread serverThread = new Thread(() -> {
            try {
                gate.startAndWaitUntilUnlocked();
            } catch (Exception ignored) {
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        waitForPortOpen(port);

        try {
            // Unauthorized IP gets 0 bytes from Sealed Gate
            String blocked = sendRawHttp(port, "/", "198.51.100.55");
            assertThat(blocked).isEmpty();

            // Whitelisted IP receives normal Sealed Gate response
            String allowed = sendRawHttp(port, "/api/vault/status", "203.0.113.10");
            assertThat(allowed).startsWith("HTTP/1.1 200").contains("\"sealed\"");
        } finally {
            gate.stop();
            serverThread.interrupt();
        }
    }

    private static String sendRawHttp(int port, String path, String xForwardedFor) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: 127.0.0.1:").append(port).append("\r\n");
            if (xForwardedFor != null) {
                req.append("X-Forwarded-For: ").append(xForwardedFor).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            try {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    buf.write(chunk, 0, n);
                }
            } catch (SocketException reset) {
                // TCP RST / connection aborted without response bytes is expected for stealth drop
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static void waitForPortOpen(int port) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket("127.0.0.1", port)) {
                return;
            } catch (IOException ignored) {
                Thread.sleep(40L);
            }
        }
        throw new IllegalStateException("Port " + port + " did not open in time");
    }
}
