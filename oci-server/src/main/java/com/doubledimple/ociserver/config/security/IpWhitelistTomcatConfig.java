package com.doubledimple.ociserver.config.security;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers {@link IpWhitelistStealthValve} on Embedded Tomcat's Engine pipeline using deferred
 * dependency providers so JPA repositories are never instantiated prematurely during Tomcat setup,
 * then binds them via {@link SmartInitializingSingleton} before the connector opens its socket.
 */
@Configuration(proxyBeanMethods = false)
public class IpWhitelistTomcatConfig {

    @Bean
    public IpWhitelistStealthValve ipWhitelistStealthValve(
            ObjectProvider<IpWhitelistService> whitelistServiceProvider,
            ObjectProvider<ClientIpResolver> clientIpResolverProvider) {
        return new IpWhitelistStealthValve(whitelistServiceProvider, clientIpResolverProvider);
    }

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> ipWhitelistTomcatCustomizer(
            IpWhitelistStealthValve valve) {
        return new WebServerFactoryCustomizer<TomcatServletWebServerFactory>() {
            @Override
            public void customize(TomcatServletWebServerFactory factory) {
                factory.addEngineValves(valve);
            }
        };
    }

    @Bean
    public SmartInitializingSingleton ipWhitelistValveBinder(final IpWhitelistStealthValve valve) {
        return new SmartInitializingSingleton() {
            @Override
            public void afterSingletonsInstantiated() {
                valve.bindDependencies();
            }
        };
    }
}
