package com.doubledimple.ociserver.config.security;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.vault.VaultBootstrapConfig;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.net.InetAddresses;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public IP / CIDR access whitelist backed by {@code SystemKVStore} (CLOB) with an in-memory lock-free
 * snapshot for sub-microsecond evaluation inside {@link IpWhitelistStealthValve}, plus an atomic file
 * mirror inside {@code dataDir} so Data Vault's pre-boot Sealed Gate enforces the same rules.
 */
@Slf4j
@Service
public class IpWhitelistService {

    public static final String CONFIG_KEY = "security.ip.whitelist.config";
    public static final String ENV_EMERGENCY_DISABLE = "OCI_IP_WHITELIST_DISABLED";
    public static final String PROP_EMERGENCY_DISABLE = "ip-whitelist.disable";
    public static final String MIRROR_FILE_NAME = "ip-whitelist.json";
    public static final int MAX_ENTRIES = 200;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private SystemKVStoreRepository kvStoreRepository;

    @Value("${ip-whitelist.disable:false}")
    private boolean propertyDisabled;

    @Value("${spring.datasource.url:}")
    private String datasourceUrl;

    private Path customMirrorFile;

    private final Object writeLock = new Object();
    private volatile Snapshot snapshot = Snapshot.disabled();

    public IpWhitelistService() {
    }

    /** Package-private constructor for unit and integration tests without full Spring context. */
    IpWhitelistService(SystemKVStoreRepository kvStoreRepository, boolean propertyDisabled, Path customMirrorFile) {
        this.kvStoreRepository = kvStoreRepository;
        this.propertyDisabled = propertyDisabled;
        this.customMirrorFile = customMirrorFile;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WhitelistEntry {
        private String id;
        private String cidr;
        private String remark;
        private String createdAt;

        public WhitelistEntry() {
        }

        public WhitelistEntry(String id, String cidr, String remark, String createdAt) {
            this.id = id;
            this.cidr = cidr;
            this.remark = remark;
            this.createdAt = createdAt;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getCidr() {
            return cidr;
        }

        public void setCidr(String cidr) {
            this.cidr = cidr;
        }

        public String getRemark() {
            return remark;
        }

        public void setRemark(String remark) {
            this.remark = remark;
        }

        public String getCreatedAt() {
            return createdAt;
        }

        public void setCreatedAt(String createdAt) {
            this.createdAt = createdAt;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WhitelistConfig {
        private boolean enabled;
        private boolean allowLoopback = false;
        private List<WhitelistEntry> entries = new ArrayList<WhitelistEntry>();
        private String updatedAt;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAllowLoopback() {
            return allowLoopback;
        }

        public void setAllowLoopback(boolean allowLoopback) {
            this.allowLoopback = allowLoopback;
        }

        public List<WhitelistEntry> getEntries() {
            return entries;
        }

        public void setEntries(List<WhitelistEntry> entries) {
            this.entries = entries != null ? entries : new ArrayList<WhitelistEntry>();
        }

        public String getUpdatedAt() {
            return updatedAt;
        }

        public void setUpdatedAt(String updatedAt) {
            this.updatedAt = updatedAt;
        }
    }

    public static final class MatchResult {
        private final boolean allowed;
        private final String matchType; // disabled | bypass | loopback | rule | blocked
        private final String matchedCidr;
        private final String matchedRemark;
        private final String clientIp;

        public MatchResult(boolean allowed, String matchType, String matchedCidr, String matchedRemark, String clientIp) {
            this.allowed = allowed;
            this.matchType = matchType;
            this.matchedCidr = matchedCidr;
            this.matchedRemark = matchedRemark;
            this.clientIp = clientIp;
        }

        public boolean isAllowed() {
            return allowed;
        }

        public String getMatchType() {
            return matchType;
        }

        public String getMatchedCidr() {
            return matchedCidr;
        }

        public String getMatchedRemark() {
            return matchedRemark;
        }

        public String getClientIp() {
            return clientIp;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            map.put("allowed", allowed);
            map.put("matchType", matchType);
            map.put("matchedCidr", matchedCidr);
            map.put("matchedRemark", matchedRemark);
            map.put("clientIp", clientIp);
            return map;
        }
    }

    static final class CompiledRule {
        final WhitelistEntry entry;
        final byte[] address;
        final int prefix;
        final String canonicalCidr;

        CompiledRule(WhitelistEntry entry, byte[] address, int prefix, String canonicalCidr) {
            this.entry = entry;
            this.address = address;
            this.prefix = prefix;
            this.canonicalCidr = canonicalCidr;
        }

        boolean matches(InetAddress candidate) {
            byte[] other = candidate.getAddress();
            if (address.length != other.length) {
                return false;
            }
            int wholeBytes = prefix / 8;
            for (int i = 0; i < wholeBytes; i++) {
                if (address[i] != other[i]) {
                    return false;
                }
            }
            int remaining = prefix % 8;
            if (remaining == 0) {
                return true;
            }
            int mask = 0xff << (8 - remaining);
            return (address[wholeBytes] & mask) == (other[wholeBytes] & mask);
        }
    }

    public static final class Snapshot {
        final boolean enabled;
        final boolean allowLoopback;
        final List<CompiledRule> rules;
        final WhitelistConfig config;

        Snapshot(boolean enabled, boolean allowLoopback, List<CompiledRule> rules, WhitelistConfig config) {
            this.enabled = enabled;
            this.allowLoopback = allowLoopback;
            this.rules = Collections.unmodifiableList(rules);
            this.config = config;
        }

        static Snapshot disabled() {
            WhitelistConfig cfg = new WhitelistConfig();
            cfg.setEnabled(false);
            cfg.setAllowLoopback(false);
            return new Snapshot(false, false, Collections.<CompiledRule>emptyList(), cfg);
        }
    }

    @PostConstruct
    public void reloadFromDatabase() {
        try {
            if (kvStoreRepository == null) {
                this.snapshot = Snapshot.disabled();
                return;
            }
            Optional<SystemKVStore> found = kvStoreRepository.findByKey(CONFIG_KEY);
            if (!found.isPresent() || found.get().getLocalValue() == null || found.get().getLocalValue().trim().isEmpty()) {
                this.snapshot = Snapshot.disabled();
                syncMirrorQuietly(this.snapshot.config);
                return;
            }
            WhitelistConfig cfg = MAPPER.readValue(found.get().getLocalValue(), WhitelistConfig.class);
            this.snapshot = compile(cfg);
            syncMirrorQuietly(cfg);
            if (this.snapshot.enabled) {
                log.info("[IpWhitelist] 已加载 IP 访问白名单: {} 条规则 (allowLoopback={}, emergencyBypass={})",
                        this.snapshot.rules.size(), this.snapshot.allowLoopback, isEmergencyBypassActive());
            }
        } catch (Exception e) {
            log.error("[IpWhitelist] 加载 IP 白名单配置失败，回退为未启用状态以避免误拦截: {}", e.getMessage());
            this.snapshot = Snapshot.disabled();
        }
    }

    public boolean isEmergencyBypassActive() {
        return isEmergencyBypassActive(this.propertyDisabled);
    }

    public static boolean isEmergencyBypassActive(boolean propertyDisabled) {
        if (propertyDisabled) {
            return true;
        }
        String sysProp = System.getProperty(PROP_EMERGENCY_DISABLE);
        if ("true".equalsIgnoreCase(sysProp) || "1".equals(sysProp)) {
            return true;
        }
        String env = System.getenv(ENV_EMERGENCY_DISABLE);
        return "true".equalsIgnoreCase(env) || "1".equals(env);
    }

    public boolean isEnabledEffective() {
        Snapshot s = this.snapshot;
        return s.enabled && !isEmergencyBypassActive();
    }

    public boolean isEnabledConfigured() {
        return this.snapshot.enabled;
    }

    public int getRuleCount() {
        return this.snapshot.rules.size();
    }

    /** Fast hot-path check used directly inside {@link IpWhitelistStealthValve}. */
    public boolean isAllowed(String clientIp) {
        Snapshot s = this.snapshot;
        if (!s.enabled || isEmergencyBypassActive()) {
            return true;
        }
        return evaluateAgainstSnapshot(s, clientIp, true).isAllowed();
    }

    /**
     * Loads and compiles the pre-boot mirror file under {@code dataDir} for Data Vault's Sealed Gate.
     * Falls back to disabled if absent or unreadable so legitimate startup never breaks.
     */
    public static Snapshot loadMirrorSnapshot(Path dataDir) {
        if (dataDir == null) {
            return Snapshot.disabled();
        }
        Path file = dataDir.resolve(MIRROR_FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return Snapshot.disabled();
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length == 0) {
                return Snapshot.disabled();
            }
            WhitelistConfig cfg = MAPPER.readValue(new String(bytes, StandardCharsets.UTF_8), WhitelistConfig.class);
            return compile(cfg);
        } catch (Exception e) {
            log.warn("[IpWhitelist] 读取镜像配置 {} 失败，Sealed Gate 回退为不拦截: {}", file, e.getMessage());
            return Snapshot.disabled();
        }
    }

    public static boolean isAllowedBySnapshot(Snapshot snapshot, String clientIp, boolean propertyDisabled) {
        if (snapshot == null || !snapshot.enabled || isEmergencyBypassActive(propertyDisabled)) {
            return true;
        }
        return evaluateAgainstSnapshot(snapshot, clientIp, true).isAllowed();
    }

    /** Evaluate any IP against the live configured rules (ignoring enabled toggle when {@code simulateEnabled} is true). */
    public MatchResult evaluate(String clientIp, boolean simulateEnabled) {
        Snapshot s = this.snapshot;
        if (!simulateEnabled) {
            if (!s.enabled) {
                return new MatchResult(true, "disabled", null, null, clientIp);
            }
            if (isEmergencyBypassActive()) {
                return new MatchResult(true, "bypass", null, null, clientIp);
            }
        }
        return evaluateAgainstSnapshot(s, clientIp, true);
    }

    /** Simulate evaluating an IP against an arbitrary unsaved draft (used by the Settings UI test tool). */
    public MatchResult simulateDraft(String candidateIp, boolean allowLoopback, List<WhitelistEntry> draftEntries) {
        WhitelistConfig cfg = new WhitelistConfig();
        cfg.setEnabled(true);
        cfg.setAllowLoopback(allowLoopback);
        cfg.setEntries(normalizeEntries(draftEntries));
        Snapshot temp = compile(cfg);
        return evaluateAgainstSnapshot(temp, candidateIp, true);
    }

    public Map<String, Object> getStatusView(String currentClientIp) {
        Snapshot s = this.snapshot;
        MatchResult currentCheck = evaluateAgainstSnapshot(s, currentClientIp, true);
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("enabled", s.enabled);
        map.put("effectiveEnabled", isEnabledEffective());
        map.put("emergencyBypass", isEmergencyBypassActive());
        map.put("allowLoopback", s.allowLoopback);
        map.put("entries", s.config.getEntries());
        map.put("ruleCount", s.rules.size());
        map.put("maxEntries", MAX_ENTRIES);
        map.put("updatedAt", s.config.getUpdatedAt());
        map.put("currentClientIp", currentClientIp);
        map.put("currentIsLoopback", isLoopbackIp(currentClientIp));
        map.put("currentIpAllowed", currentCheck.isAllowed());
        map.put("currentMatchedCidr", currentCheck.getMatchedCidr());
        map.put("currentMatchType", currentCheck.getMatchType());
        return map;
    }

    public Map<String, Object> getSummary() {
        Snapshot s = this.snapshot;
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("enabled", s.enabled);
        map.put("effectiveEnabled", isEnabledEffective());
        map.put("emergencyBypass", isEmergencyBypassActive());
        map.put("ruleCount", s.rules.size());
        return map;
    }

    /**
     * Validate, persist, and immediately activate updated IP whitelist configuration.
     * Enforces anti-lockout checks so the administrator cannot accidentally block their own IP.
     */
    public Map<String, Object> saveConfig(
            boolean enabled,
            boolean allowLoopback,
            List<WhitelistEntry> rawEntries,
            String currentClientIp) throws Exception {
        synchronized (writeLock) {
            List<WhitelistEntry> cleaned = normalizeEntries(rawEntries);
            if (cleaned.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("白名单规则数量不能超过 " + MAX_ENTRIES + " 条");
            }
            if (enabled && cleaned.isEmpty()) {
                throw new IllegalArgumentException("开启 IP 白名单前，请至少绑定一个允许访问的 IP 或网段");
            }

            WhitelistConfig nextCfg = new WhitelistConfig();
            nextCfg.setEnabled(enabled);
            nextCfg.setAllowLoopback(allowLoopback);
            nextCfg.setEntries(cleaned);
            nextCfg.setUpdatedAt(Instant.now().toString());

            Snapshot compiled = compile(nextCfg);

            // Anti-lockout check: when enabled, verify the administrator's current IP is permitted!
            if (enabled && !isEmergencyBypassActive()) {
                MatchResult selfCheck = evaluateAgainstSnapshot(compiled, currentClientIp, true);
                if (!selfCheck.isAllowed()) {
                    throw new IllegalArgumentException(
                            "防自锁拦截：当前访问 IP (" + (currentClientIp != null ? currentClientIp : "unknown")
                                    + ") 未在白名单规则内，请先点击「一键添加当前 IP」后再开启。");
                }
            }

            String json = MAPPER.writeValueAsString(nextCfg);
            if (kvStoreRepository != null) {
                SystemKVStore entity = kvStoreRepository.findByKey(CONFIG_KEY).orElseGet(SystemKVStore::new);
                entity.setKey(CONFIG_KEY);
                entity.setLocalValue(json);
                entity.setRemark("公网 IP 访问白名单配置");
                kvStoreRepository.save(entity);
            }

            this.snapshot = compiled;
            syncMirrorQuietly(nextCfg);
            log.info("[IpWhitelist] 已更新 IP 访问白名单: enabled={}, allowLoopback={}, rules={}, operatorIp={}",
                    enabled, allowLoopback, compiled.rules.size(), currentClientIp);
            return getStatusView(currentClientIp);
        }
    }

    private Path resolveMirrorFile() {
        if (customMirrorFile != null) {
            return customMirrorFile;
        }
        if (datasourceUrl != null && datasourceUrl.startsWith("jdbc:h2:file:")) {
            VaultBootstrapConfig.H2Location loc = VaultBootstrapConfig.parseH2Location(datasourceUrl);
            return loc.dataDir.resolve(MIRROR_FILE_NAME);
        }
        return null;
    }

    private void syncMirrorQuietly(WhitelistConfig cfg) {
        Path mirror = resolveMirrorFile();
        if (mirror == null) {
            return;
        }
        try {
            Path parent = mirror.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (cfg == null || (!cfg.isEnabled() && (cfg.getEntries() == null || cfg.getEntries().isEmpty()))) {
                Files.deleteIfExists(mirror);
                return;
            }
            String json = MAPPER.writeValueAsString(cfg);
            Path tmp = mirror.resolveSibling(mirror.getFileName().toString() + ".tmp");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, mirror, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ignored) {
                Files.move(tmp, mirror, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("[IpWhitelist] 同步本地镜像配置 {} 失败（不影响主服务生效）: {}", mirror, e.getMessage());
        }
    }

    public static boolean isLoopbackIp(String ipStr) {
        InetAddress addr = parseIpLiteral(ipStr);
        return addr != null && addr.isLoopbackAddress();
    }

    public static InetAddress parseIpLiteral(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.isEmpty() || s.length() > 45 || s.indexOf('%') >= 0) {
            return null;
        }
        try {
            return InetAddresses.forString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static CompiledRule parseRule(WhitelistEntry entry) {
        if (entry == null || entry.getCidr() == null || entry.getCidr().trim().isEmpty()) {
            throw new IllegalArgumentException("IP 或网段不能为空");
        }
        String raw = entry.getCidr().trim();
        String[] parts = raw.split("/", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("IP/网段格式无效: " + raw);
        }
        InetAddress ip = parseIpLiteral(parts[0]);
        if (ip == null) {
            throw new IllegalArgumentException("无效的 IP 地址: " + raw);
        }
        byte[] addr = ip.getAddress();
        boolean mappedIpv4 = parts[0].contains(":") && addr.length == 4;
        int totalBits = mappedIpv4 ? 128 : addr.length * 8;
        int prefix = totalBits;
        if (parts.length == 2) {
            if (!parts[1].matches("[0-9]{1,3}")) {
                throw new IllegalArgumentException("无效的 CIDR 掩码: " + raw);
            }
            prefix = Integer.parseInt(parts[1]);
        }
        // Reject /0 (allow-all wildcard) to keep whitelist meaningful
        if (prefix <= 0 || prefix > totalBits || (mappedIpv4 && prefix <= 96)) {
            throw new IllegalArgumentException("CIDR 前缀范围无效（不允许 /0 全放行）: " + raw);
        }
        int effectivePrefix = mappedIpv4 ? prefix - 96 : prefix;
        byte[] networkBytes = maskToNetworkAddress(addr, effectivePrefix);
        String canonicalIp;
        try {
            canonicalIp = InetAddresses.toAddrString(InetAddress.getByAddress(networkBytes));
        } catch (UnknownHostException e) {
            canonicalIp = InetAddresses.toAddrString(ip);
        }
        String canonicalCidr = (parts.length == 2 && effectivePrefix < addr.length * 8)
                ? canonicalIp + "/" + effectivePrefix
                : canonicalIp;
        return new CompiledRule(entry, networkBytes, effectivePrefix, canonicalCidr);
    }

    private static byte[] maskToNetworkAddress(byte[] addr, int prefix) {
        byte[] masked = Arrays.copyOf(addr, addr.length);
        int wholeBytes = prefix / 8;
        int remaining = prefix % 8;
        if (wholeBytes < masked.length) {
            if (remaining > 0) {
                int mask = 0xff << (8 - remaining);
                masked[wholeBytes] = (byte) (masked[wholeBytes] & mask);
                Arrays.fill(masked, wholeBytes + 1, masked.length, (byte) 0);
            } else {
                Arrays.fill(masked, wholeBytes, masked.length, (byte) 0);
            }
        }
        return masked;
    }

    private static List<WhitelistEntry> normalizeEntries(List<WhitelistEntry> rawEntries) {
        List<WhitelistEntry> result = new ArrayList<WhitelistEntry>();
        if (rawEntries == null) {
            return result;
        }
        Set<String> seen = new LinkedHashSet<String>();
        String now = Instant.now().toString();
        for (WhitelistEntry raw : rawEntries) {
            if (raw == null || raw.getCidr() == null || raw.getCidr().trim().isEmpty()) {
                continue;
            }
            CompiledRule parsed = parseRule(raw);
            if (!seen.add(parsed.canonicalCidr)) {
                continue;
            }
            String id = (raw.getId() != null && !raw.getId().trim().isEmpty())
                    ? raw.getId().trim()
                    : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String remark = raw.getRemark() != null ? raw.getRemark().trim() : "";
            if (remark.length() > 64) {
                remark = remark.substring(0, 64);
            }
            String createdAt = (raw.getCreatedAt() != null && !raw.getCreatedAt().trim().isEmpty())
                    ? raw.getCreatedAt().trim()
                    : now;
            result.add(new WhitelistEntry(id, parsed.canonicalCidr, remark, createdAt));
        }
        return result;
    }

    private static Snapshot compile(WhitelistConfig cfg) {
        if (cfg == null) {
            return Snapshot.disabled();
        }
        List<CompiledRule> rules = new ArrayList<CompiledRule>();
        if (cfg.getEntries() != null) {
            for (WhitelistEntry entry : cfg.getEntries()) {
                if (entry != null && entry.getCidr() != null && !entry.getCidr().trim().isEmpty()) {
                    rules.add(parseRule(entry));
                }
            }
        }
        return new Snapshot(cfg.isEnabled(), cfg.isAllowLoopback(), rules, cfg);
    }

    private static MatchResult evaluateAgainstSnapshot(Snapshot s, String ipStr, boolean respectLoopback) {
        InetAddress addr = parseIpLiteral(ipStr);
        if (addr == null) {
            return new MatchResult(false, "blocked", null, null, ipStr);
        }
        String canonical = InetAddresses.toAddrString(addr);
        for (CompiledRule rule : s.rules) {
            if (rule.matches(addr)) {
                return new MatchResult(true, "rule", rule.canonicalCidr, rule.entry.getRemark(), canonical);
            }
        }
        if (respectLoopback && s.allowLoopback && addr.isLoopbackAddress()) {
            return new MatchResult(true, "loopback", canonical, null, canonical);
        }
        return new MatchResult(false, "blocked", null, null, canonical);
    }
}
