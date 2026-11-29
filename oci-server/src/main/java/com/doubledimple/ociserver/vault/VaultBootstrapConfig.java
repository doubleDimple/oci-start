package com.doubledimple.ociserver.vault;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * Resolves core vault / H2 / port settings before Spring Boot starts
 * (needed by the Sealed Gate server, H2 migrator, and CLI tool).
 */
public final class VaultBootstrapConfig {

    private final int serverPort;
    private final String datasourceUrl;
    private final String datasourceUsername;
    private final String datasourcePassword;
    private final Path dataDir;
    private final String dbName;
    private final Path uploadDir;
    private final String trustedProxies;
    private final boolean ipWhitelistDisabled;

    public VaultBootstrapConfig(
            int serverPort,
            String datasourceUrl,
            String datasourceUsername,
            String datasourcePassword,
            Path dataDir,
            String dbName,
            Path uploadDir) {
        this(serverPort, datasourceUrl, datasourceUsername, datasourcePassword, dataDir, dbName, uploadDir, "", false);
    }

    public VaultBootstrapConfig(
            int serverPort,
            String datasourceUrl,
            String datasourceUsername,
            String datasourcePassword,
            Path dataDir,
            String dbName,
            Path uploadDir,
            String trustedProxies,
            boolean ipWhitelistDisabled) {
        this.serverPort = serverPort;
        this.datasourceUrl = datasourceUrl;
        this.datasourceUsername = datasourceUsername;
        this.datasourcePassword = datasourcePassword;
        this.dataDir = dataDir;
        this.dbName = dbName;
        this.uploadDir = uploadDir;
        this.trustedProxies = trustedProxies != null ? trustedProxies : "";
        this.ipWhitelistDisabled = ipWhitelistDisabled;
    }

    public String getTrustedProxies() {
        return trustedProxies;
    }

    public boolean isIpWhitelistDisabled() {
        return ipWhitelistDisabled;
    }

    public int getServerPort() {
        return serverPort;
    }

    public String getDatasourceUrl() {
        return datasourceUrl;
    }

    public String getDatasourceUsername() {
        return datasourceUsername;
    }

    public String getDatasourcePassword() {
        return datasourcePassword;
    }

    public Path getDataDir() {
        return dataDir;
    }

    public String getDbName() {
        return dbName;
    }

    public Path getUploadDir() {
        return uploadDir;
    }

    public static VaultBootstrapConfig resolve(String[] args) {
        Map<String, Object> baseYaml = loadClasspathYaml("application.yml");
        String profile = firstNonBlank(
                findArg(args, "spring.profiles.active"),
                System.getProperty("spring.profiles.active"),
                System.getenv("SPRING_PROFILES_ACTIVE"),
                getNestedString(baseYaml, "spring", "profiles", "active"),
                "release"
        );
        Map<String, Object> profileYaml = loadClasspathYaml("application-" + profile + ".yml");
        Map<String, Object> extYaml = loadExternalYaml(Paths.get("application.yml"));
        Map<String, Object> extProfileYaml = loadExternalYaml(Paths.get("application-" + profile + ".yml"));
        Map<String, Object> cfgYaml = loadExternalYaml(Paths.get("config", "application.yml"));
        Map<String, Object> cfgProfileYaml = loadExternalYaml(Paths.get("config", "application-" + profile + ".yml"));

        String portStr = firstNonBlank(
                findArg(args, "server.port"),
                System.getProperty("server.port"),
                System.getProperty("SERVER_PORT"),
                System.getenv("SERVER_PORT"),
                getNestedString(cfgProfileYaml, "server", "port"),
                getNestedString(cfgYaml, "server", "port"),
                getNestedString(extProfileYaml, "server", "port"),
                getNestedString(extYaml, "server", "port"),
                getNestedString(profileYaml, "server", "port"),
                getNestedString(baseYaml, "server", "port"),
                "9856"
        );
        int port = 9856;
        try {
            port = Integer.parseInt(portStr.trim());
        } catch (NumberFormatException ignored) {
        }

        String url = firstNonBlank(
                findArg(args, "spring.datasource.url"),
                System.getProperty("spring.datasource.url"),
                System.getenv("SPRING_DATASOURCE_URL"),
                getNestedString(cfgProfileYaml, "spring", "datasource", "url"),
                getNestedString(cfgYaml, "spring", "datasource", "url"),
                getNestedString(extProfileYaml, "spring", "datasource", "url"),
                getNestedString(extYaml, "spring", "datasource", "url"),
                getNestedString(profileYaml, "spring", "datasource", "url"),
                getNestedString(baseYaml, "spring", "datasource", "url"),
                "jdbc:h2:file:./data/vps_db;DB_CLOSE_ON_EXIT=FALSE"
        );

        String user = firstNonBlank(
                findArg(args, "spring.datasource.username"),
                System.getProperty("spring.datasource.username"),
                System.getenv("SPRING_DATASOURCE_USERNAME"),
                getNestedString(cfgProfileYaml, "spring", "datasource", "username"),
                getNestedString(cfgYaml, "spring", "datasource", "username"),
                getNestedString(extProfileYaml, "spring", "datasource", "username"),
                getNestedString(extYaml, "spring", "datasource", "username"),
                getNestedString(profileYaml, "spring", "datasource", "username"),
                getNestedString(baseYaml, "spring", "datasource", "username"),
                "oci-start-sa_admin"
        );

        String password = firstNonBlank(
                findArg(args, "spring.datasource.password"),
                System.getProperty("spring.datasource.password"),
                System.getenv("SPRING_DATASOURCE_PASSWORD"),
                getNestedString(cfgProfileYaml, "spring", "datasource", "password"),
                getNestedString(cfgYaml, "spring", "datasource", "password"),
                getNestedString(extProfileYaml, "spring", "datasource", "password"),
                getNestedString(extYaml, "spring", "datasource", "password"),
                getNestedString(profileYaml, "spring", "datasource", "password"),
                getNestedString(baseYaml, "spring", "datasource", "password"),
                "QWWQE^$%#^20240190ghf"
        );

        String uploadPathStr = firstNonBlank(
                findArg(args, "baseFile.filePath"),
                System.getProperty("baseFile.filePath"),
                System.getenv("BASEFILE_FILEPATH"),
                getNestedString(cfgProfileYaml, "baseFile", "filePath"),
                getNestedString(cfgYaml, "baseFile", "filePath"),
                getNestedString(extProfileYaml, "baseFile", "filePath"),
                getNestedString(extYaml, "baseFile", "filePath"),
                getNestedString(profileYaml, "baseFile", "filePath"),
                getNestedString(baseYaml, "baseFile", "filePath"),
                "./data/upload/"
        );

        String trustedProxies = firstNonBlank(
                findArg(args, "client-ip.trusted-proxies"),
                System.getProperty("client-ip.trusted-proxies"),
                System.getenv("CLIENT_IP_TRUSTED_PROXIES"),
                getNestedString(cfgProfileYaml, "client-ip", "trusted-proxies"),
                getNestedString(cfgYaml, "client-ip", "trusted-proxies"),
                getNestedString(extProfileYaml, "client-ip", "trusted-proxies"),
                getNestedString(extYaml, "client-ip", "trusted-proxies"),
                getNestedString(profileYaml, "client-ip", "trusted-proxies"),
                getNestedString(baseYaml, "client-ip", "trusted-proxies"),
                ""
        );

        String disableWlStr = firstNonBlank(
                findArg(args, "ip-whitelist.disable"),
                System.getProperty("ip-whitelist.disable"),
                System.getenv("OCI_IP_WHITELIST_DISABLED"),
                getNestedString(cfgProfileYaml, "ip-whitelist", "disable"),
                getNestedString(cfgYaml, "ip-whitelist", "disable"),
                getNestedString(extProfileYaml, "ip-whitelist", "disable"),
                getNestedString(extYaml, "ip-whitelist", "disable"),
                getNestedString(profileYaml, "ip-whitelist", "disable"),
                getNestedString(baseYaml, "ip-whitelist", "disable"),
                "false"
        );
        boolean ipWhitelistDisabled = "true".equalsIgnoreCase(disableWlStr) || "1".equals(disableWlStr);

        H2Location loc = parseH2Location(url);
        Path uploadDir = Paths.get(uploadPathStr).toAbsolutePath().normalize();
        return new VaultBootstrapConfig(
                port, url, user, password, loc.dataDir, loc.dbName, uploadDir, trustedProxies, ipWhitelistDisabled);
    }

    public static final class H2Location {
        public final Path dataDir;
        public final String dbName;

        public H2Location(Path dataDir, String dbName) {
            this.dataDir = dataDir;
            this.dbName = dbName;
        }
    }

    /** Parse {@code jdbc:h2:file:./data/vps_db;...} into normalized directory + database base name. */
    public static H2Location parseH2Location(String jdbcUrl) {
        Path defaultDir = Paths.get("./data").toAbsolutePath().normalize();
        String defaultDb = "vps_db";
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:h2:")) {
            return new H2Location(defaultDir, defaultDb);
        }
        String rest = jdbcUrl.substring("jdbc:h2:".length());
        if (rest.startsWith("file:")) {
            rest = rest.substring("file:".length());
        } else if (rest.startsWith("mem:") || rest.startsWith("tcp:") || rest.startsWith("ssl:")) {
            return new H2Location(defaultDir, defaultDb);
        }
        int semi = rest.indexOf(';');
        if (semi >= 0) {
            rest = rest.substring(0, semi);
        }
        if (rest.trim().isEmpty()) {
            return new H2Location(defaultDir, defaultDb);
        }
        Path dbPath = Paths.get(rest.trim()).toAbsolutePath().normalize();
        Path parent = dbPath.getParent() != null ? dbPath.getParent() : defaultDir;
        String name = dbPath.getFileName() != null ? dbPath.getFileName().toString() : defaultDb;
        return new H2Location(parent, name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadClasspathYaml(String resourceName) {
        try (InputStream in = VaultBootstrapConfig.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) {
                return null;
            }
            Object parsed = new Yaml().load(in);
            return parsed instanceof Map ? (Map<String, Object>) parsed : null;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadExternalYaml(Path path) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path)) {
            Object parsed = new Yaml().load(in);
            return parsed instanceof Map ? (Map<String, Object>) parsed : null;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static String getNestedString(Map<String, Object> map, String... keys) {
        Object cur = map;
        for (String key : keys) {
            if (!(cur instanceof Map)) {
                return null;
            }
            cur = ((Map<String, Object>) cur).get(key);
            if (cur == null) {
                return null;
            }
        }
        String str = String.valueOf(cur).trim();
        return str.isEmpty() ? null : str;
    }

    private static String findArg(String[] args, String key) {
        if (args == null) {
            return null;
        }
        String prefix = "--" + key + "=";
        for (String arg : args) {
            if (arg != null && arg.startsWith(prefix)) {
                String val = arg.substring(prefix.length()).trim();
                if (!val.isEmpty()) {
                    return val;
                }
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }
}
