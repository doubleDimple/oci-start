package com.doubledimple.ociserver.config.security;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.config.security.IpWhitelistService.MatchResult;
import com.doubledimple.ociserver.config.security.IpWhitelistService.WhitelistEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IpWhitelistServiceTest {

    @TempDir
    Path tempDir;

    private IpWhitelistService createService(AtomicReference<SystemKVStore> storeRef, boolean propertyDisabled) {
        SystemKVStoreRepository repo = mock(SystemKVStoreRepository.class);
        when(repo.findByKey(IpWhitelistService.CONFIG_KEY)).thenAnswer(inv -> Optional.ofNullable(storeRef.get()));
        when(repo.save(any(SystemKVStore.class))).thenAnswer(inv -> {
            SystemKVStore entity = inv.getArgument(0);
            storeRef.set(entity);
            return entity;
        });
        return new IpWhitelistService(repo, propertyDisabled, tempDir.resolve(IpWhitelistService.MIRROR_FILE_NAME));
    }

    @Test
    void disabledByDefaultAllowsAllIps() {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, false);
        service.reloadFromDatabase();

        assertFalse(service.isEnabledConfigured());
        assertFalse(service.isEnabledEffective());
        assertEquals(false, service.getStatusView("127.0.0.1").get("allowLoopback"));
        assertTrue(service.isAllowed("203.0.113.50"));
        assertTrue(service.isAllowed("unknown"));
    }

    @Test
    void savesValidRulesCanonicalizesCidrsAndEnforcesBitBoundaries() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, false);

        List<WhitelistEntry> entries = Arrays.asList(
                new WhitelistEntry(null, "203.0.113.10/32", "Office", null),
                new WhitelistEntry(null, "198.51.100.129/25", "Home Subnet", null),
                new WhitelistEntry(null, "198.51.100.200/25", "Duplicate Subnet", null),
                new WhitelistEntry(null, "2001:0db8:0001::0005/48", "IPv6 Net", null),
                new WhitelistEntry(null, "::ffff:192.0.2.15/128", "Mapped v4", null)
        );

        Map<String, Object> status = service.saveConfig(true, false, entries, "203.0.113.10");

        assertEquals(true, status.get("enabled"));
        assertEquals(true, status.get("effectiveEnabled"));
        assertEquals(4, status.get("ruleCount"));
        assertEquals(true, status.get("currentIpAllowed"));
        assertEquals("203.0.113.10", status.get("currentMatchedCidr"));

        // Verify canonicalization & deduplication
        @SuppressWarnings("unchecked")
        List<WhitelistEntry> saved = (List<WhitelistEntry>) status.get("entries");
        assertThat(saved).extracting(WhitelistEntry::getCidr)
                .containsExactly("203.0.113.10", "198.51.100.128/25", "2001:db8:1::/48", "192.0.2.15");

        // Exact & CIDR boundaries
        assertTrue(service.isAllowed("203.0.113.10"));
        assertFalse(service.isAllowed("203.0.113.11"));
        assertTrue(service.isAllowed("198.51.100.128"));
        assertTrue(service.isAllowed("198.51.100.255"));
        assertFalse(service.isAllowed("198.51.100.127"));
        assertTrue(service.isAllowed("2001:db8:1:ffff::1"));
        assertFalse(service.isAllowed("2001:db8:2::1"));
        assertTrue(service.isAllowed("192.0.2.15"));
        assertTrue(service.isAllowed("::ffff:192.0.2.15"));
        assertFalse(service.isAllowed("127.0.0.1")); // allowLoopback = false
        assertFalse(service.isAllowed("unknown"));

        // Reload from persisted KV store + mirror snapshot matches
        assertTrue(Files.isRegularFile(tempDir.resolve(IpWhitelistService.MIRROR_FILE_NAME)));
        IpWhitelistService reloaded = createService(store, false);
        reloaded.reloadFromDatabase();
        assertTrue(reloaded.isEnabledEffective());
        assertTrue(reloaded.isAllowed("198.51.100.200"));
        assertFalse(reloaded.isAllowed("198.51.100.10"));

        IpWhitelistService.Snapshot mirror = IpWhitelistService.loadMirrorSnapshot(tempDir);
        assertTrue(IpWhitelistService.isAllowedBySnapshot(mirror, "203.0.113.10", false));
        assertFalse(IpWhitelistService.isAllowedBySnapshot(mirror, "8.8.8.8", false));
        assertTrue(IpWhitelistService.isAllowedBySnapshot(mirror, "8.8.8.8", true));
    }

    @Test
    void antiLockoutPreventsEnablingWithoutCurrentIpOrWithEmptyEntries() {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, false);

        IllegalArgumentException emptyErr = assertThrows(IllegalArgumentException.class, () ->
                service.saveConfig(true, true, Collections.emptyList(), "127.0.0.1"));
        assertThat(emptyErr.getMessage()).contains("至少绑定一个");

        List<WhitelistEntry> onlyOther = Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "", null));
        IllegalArgumentException lockoutErr = assertThrows(IllegalArgumentException.class, () ->
                service.saveConfig(true, false, onlyOther, "198.51.100.44"));
        assertThat(lockoutErr.getMessage()).contains("防自锁拦截").contains("198.51.100.44");

        // Unresolvable client IP also triggers anti-lockout
        IllegalArgumentException unknownErr = assertThrows(IllegalArgumentException.class, () ->
                service.saveConfig(true, true, onlyOther, "unknown"));
        assertThat(unknownErr.getMessage()).contains("防自锁拦截");
        assertFalse(service.isEnabledConfigured());
    }

    @Test
    void allowLoopbackPermitsLocalhostEvenWhenOnlyPublicIpIsListed() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, false);

        List<WhitelistEntry> entries = Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "Home", null));
        service.saveConfig(true, true, entries, "127.0.0.1");

        assertTrue(service.isAllowed("127.0.0.1"));
        assertTrue(service.isAllowed("::1"));
        assertTrue(service.isAllowed("203.0.113.10"));
        assertFalse(service.isAllowed("203.0.113.99"));
    }

    @Test
    void emergencyBypassOverridesEnabledWhitelist() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, true);

        List<WhitelistEntry> entries = Collections.singletonList(new WhitelistEntry(null, "203.0.113.10", "Home", null));
        service.saveConfig(true, false, entries, "198.51.100.99");

        assertTrue(service.isEnabledConfigured());
        assertTrue(service.isEmergencyBypassActive());
        assertFalse(service.isEnabledEffective());
        assertTrue(service.isAllowed("8.8.8.8"));
        assertEquals("bypass", service.evaluate("8.8.8.8", false).getMatchType());
    }

    @Test
    void simulateDraftEvaluatesUnsavedRulesWithoutMutatingLiveState() {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        IpWhitelistService service = createService(store, false);

        List<WhitelistEntry> draft = Collections.singletonList(new WhitelistEntry(null, "10.20.30.0/24", "VPN", null));
        MatchResult ok = service.simulateDraft("10.20.30.88", false, draft);
        MatchResult blocked = service.simulateDraft("10.20.31.1", false, draft);

        assertTrue(ok.isAllowed());
        assertEquals("rule", ok.getMatchType());
        assertEquals("10.20.30.0/24", ok.getMatchedCidr());
        assertEquals("VPN", ok.getMatchedRemark());
        assertFalse(blocked.isAllowed());
        assertEquals("blocked", blocked.getMatchType());
        assertFalse(service.isEnabledConfigured());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0.0.0.0/0", "::/0", "::ffff:127.0.0.1/96", "::ffff:127.0.0.1/95",
            "1.2.3.4/33", "::1/129", "1.2.3.4/-1", "1.2.3.4/abc",
            "localhost", "example.com", "1.2.3.4:9856", "[::1]", "::1%lo0", "1.2.3.4/24/8"
    })
    void rejectsInvalidOrWildcardRules(String invalidCidr) {
        WhitelistEntry entry = new WhitelistEntry(null, invalidCidr, "", null);
        assertThrows(IllegalArgumentException.class, () -> IpWhitelistService.parseRule(entry));
    }
}
