package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.Map;

/**
 * Dynamically rewrites Spring Boot's H2 {@code spring.datasource.url} and {@code spring.datasource.password}
 * before DataSource / Hibernate / Quartz beans initialize:
 * <ul>
 *   <li>Always appends {@code ;TRACE_LEVEL_FILE=0} so plaintext SQL statements never leak into {@code vps_db.trace.db}.</li>
 *   <li>When Data Vault H2 encryption is enabled &amp; unlocked in RAM, appends {@code ;CIPHER=AES} and prepends the RAM-only H2 file key.</li>
 * </ul>
 */
public class VaultDataSourceEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final String PROPERTY_SOURCE_NAME = "ociVaultDataSource";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String url = environment.getProperty("spring.datasource.url");
        if (url == null || !url.startsWith("jdbc:h2:")) {
            return;
        }
        VaultBootstrapConfig.H2Location loc = VaultBootstrapConfig.parseH2Location(url);
        VaultKeyHolder.configureDataDir(loc.dataDir);

        Map<String, Object> overrides = new HashMap<String, Object>();
        boolean h2Encrypted = VaultKeyHolder.isH2Encrypted();
        String effectiveUrl = VaultH2Migrator.buildEffectiveH2Url(url, h2Encrypted);
        if (!effectiveUrl.equals(url)) {
            overrides.put("spring.datasource.url", effectiveUrl);
        }

        if (h2Encrypted) {
            char[] h2FileKey = VaultKeyHolder.copyH2FileKey();
            if (h2FileKey == null) {
                throw new IllegalStateException("数据保险库已开启但尚未解锁，无法连接加密的 H2 数据库");
            }
            try {
                String origPassword = environment.getProperty("spring.datasource.password", "");
                // H2 CIPHER=AES requires "<filePassword> <userPassword>" separated by a single space.
                overrides.put("spring.datasource.password", new String(h2FileKey) + " " + origPassword);
            } finally {
                VaultCrypto.wipe(h2FileKey);
            }
        }

        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, overrides));
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;
    }
}
