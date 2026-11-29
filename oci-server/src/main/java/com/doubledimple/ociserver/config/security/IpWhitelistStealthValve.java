package com.doubledimple.ociserver.config.security;

import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import javax.servlet.ServletException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tomcat Engine-level stealth IP whitelist valve.
 *
 * <p>Executes before all Servlet filters, SaToken, Spring MVC, static assets, WebSocket upgrades,
 * monitoring endpoints, Open API, and Tomcat error pages. Unauthorized client IPs have their
 * underlying TCP connection immediately aborted via {@link ActionCode#CLOSE_NOW} with ZERO bytes
 * written — browsers display their native unreachable / empty-response error and port scanners see
 * no HTTP status code, headers, or console fingerprint.</p>
 */
public class IpWhitelistStealthValve extends ValveBase {

    private static final Logger log = LoggerFactory.getLogger(IpWhitelistStealthValve.class);

    private final ObjectProvider<IpWhitelistService> whitelistServiceProvider;
    private final ObjectProvider<ClientIpResolver> clientIpResolverProvider;
    private final AtomicReference<IpWhitelistService> whitelistServiceRef = new AtomicReference<IpWhitelistService>();
    private final AtomicReference<ClientIpResolver> clientIpResolverRef = new AtomicReference<ClientIpResolver>();

    public IpWhitelistStealthValve(IpWhitelistService whitelistService, ClientIpResolver clientIpResolver) {
        super(true);
        this.whitelistServiceProvider = null;
        this.clientIpResolverProvider = null;
        this.whitelistServiceRef.set(whitelistService);
        this.clientIpResolverRef.set(clientIpResolver);
    }

    public IpWhitelistStealthValve(
            ObjectProvider<IpWhitelistService> whitelistServiceProvider,
            ObjectProvider<ClientIpResolver> clientIpResolverProvider) {
        super(true);
        this.whitelistServiceProvider = whitelistServiceProvider;
        this.clientIpResolverProvider = clientIpResolverProvider;
    }

    void bindDependencies() {
        resolveWhitelistService();
        resolveClientIpResolver();
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
        IpWhitelistService whitelistService = resolveWhitelistService();
        ClientIpResolver clientIpResolver = resolveClientIpResolver();
        if (whitelistService == null || clientIpResolver == null || !whitelistService.isEnabledEffective()) {
            getNext().invoke(request, response);
            return;
        }
        String clientIp = clientIpResolver.resolve(request);
        if (whitelistService.isAllowed(clientIp)) {
            getNext().invoke(request, response);
            return;
        }
        log.debug("[IpWhitelist] 静默断开未授权 IP 访问: ip={}", clientIp);
        // Stealth drop: abort the raw Coyote connection immediately without emitting any HTTP status or header.
        try {
            request.getCoyoteRequest().action(ActionCode.CLOSE_NOW, null);
        } catch (Exception ignored) {
            response.setSuspended(true);
        }
    }

    private IpWhitelistService resolveWhitelistService() {
        IpWhitelistService service = whitelistServiceRef.get();
        if (service == null && whitelistServiceProvider != null) {
            service = whitelistServiceProvider.getIfAvailable();
            if (service != null) {
                whitelistServiceRef.compareAndSet(null, service);
            }
        }
        return service;
    }

    private ClientIpResolver resolveClientIpResolver() {
        ClientIpResolver resolver = clientIpResolverRef.get();
        if (resolver == null && clientIpResolverProvider != null) {
            resolver = clientIpResolverProvider.getIfAvailable();
            if (resolver != null) {
                clientIpResolverRef.compareAndSet(null, resolver);
            }
        }
        return resolver;
    }
}
