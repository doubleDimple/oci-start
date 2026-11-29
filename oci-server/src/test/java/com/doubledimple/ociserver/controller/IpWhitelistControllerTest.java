package com.doubledimple.ociserver.controller;

import com.doubledimple.dao.entity.SystemKVStore;
import com.doubledimple.dao.repository.SystemKVStoreRepository;
import com.doubledimple.ociserver.config.security.ClientIpResolver;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import com.doubledimple.ociserver.config.security.IpWhitelistService.WhitelistEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IpWhitelistControllerTest {

    @TempDir
    Path tempDir;

    private IpWhitelistController controller;

    @BeforeEach
    void setUp() throws Exception {
        AtomicReference<SystemKVStore> store = new AtomicReference<>();
        SystemKVStoreRepository repo = mock(SystemKVStoreRepository.class);
        when(repo.findByKey(IpWhitelistService.CONFIG_KEY)).thenAnswer(inv -> Optional.ofNullable(store.get()));
        when(repo.save(any(SystemKVStore.class))).thenAnswer(inv -> {
            SystemKVStore entity = inv.getArgument(0);
            store.set(entity);
            return entity;
        });

        IpWhitelistService service = new IpWhitelistService();
        ReflectionTestUtils.setField(service, "kvStoreRepository", repo);
        ReflectionTestUtils.setField(service, "customMirrorFile", tempDir.resolve(IpWhitelistService.MIRROR_FILE_NAME));
        service.reloadFromDatabase();

        controller = new IpWhitelistController();
        ReflectionTestUtils.setField(controller, "ipWhitelistService", service);
        ReflectionTestUtils.setField(controller, "clientIpResolver", new ClientIpResolver("127.0.0.1/32,::1/128"));
    }

    @Test
    void statusSaveSummaryAndTestEndpointsWorkEndToEnd() {
        MockHttpServletRequest req = sameOriginRequest("203.0.113.10");
        MockHttpServletResponse res = new MockHttpServletResponse();

        ResponseEntity<Map<String, Object>> initialStatus = controller.status(req, res);
        assertEquals(200, initialStatus.getStatusCodeValue());
        assertEquals("no-store", res.getHeader("Cache-Control"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) initialStatus.getBody().get("data");
        assertEquals(false, data.get("enabled"));
        assertEquals("203.0.113.10", data.get("currentClientIp"));
        assertEquals(9857, data.get("serverPort"));

        // Save with anti-lockout violation -> 400
        IpWhitelistController.SaveRequest badSave = new IpWhitelistController.SaveRequest();
        badSave.setEnabled(true);
        badSave.setAllowLoopback(false);
        badSave.setEntries(Collections.singletonList(new WhitelistEntry(null, "198.51.100.1", "Other", null)));
        ResponseEntity<Map<String, Object>> rejected = controller.save(badSave, req, new MockHttpServletResponse());
        assertEquals(400, rejected.getStatusCodeValue());
        assertThat(String.valueOf(rejected.getBody().get("message"))).contains("防自锁拦截");

        // Save including caller IP -> 200
        IpWhitelistController.SaveRequest goodSave = new IpWhitelistController.SaveRequest();
        goodSave.setEnabled(true);
        goodSave.setAllowLoopback(true);
        goodSave.setEntries(Collections.singletonList(new WhitelistEntry(null, "203.0.113.0/24", "Office", null)));
        ResponseEntity<Map<String, Object>> saved = controller.save(goodSave, req, new MockHttpServletResponse());
        assertEquals(200, saved.getStatusCodeValue());

        // Summary reflects enabled state
        ResponseEntity<Map<String, Object>> summary = controller.summary(new MockHttpServletResponse());
        @SuppressWarnings("unchecked")
        Map<String, Object> summaryData = (Map<String, Object>) summary.getBody().get("data");
        assertEquals(true, summaryData.get("enabled"));
        assertEquals(1, summaryData.get("ruleCount"));

        // Dry-run test endpoint
        IpWhitelistController.TestRequest testReq = new IpWhitelistController.TestRequest();
        testReq.setIp("203.0.113.42");
        ResponseEntity<Map<String, Object>> testResp = controller.test(testReq, req, new MockHttpServletResponse());
        assertEquals(200, testResp.getStatusCodeValue());
        @SuppressWarnings("unchecked")
        Map<String, Object> testData = (Map<String, Object>) testResp.getBody().get("data");
        assertEquals(true, testData.get("allowed"));
        assertEquals("203.0.113.0/24", testData.get("matchedCidr"));
    }

    @Test
    void rejectsCrossSiteRequestsViaSameOriginGuard() {
        MockHttpServletRequest crossSite = new MockHttpServletRequest();
        crossSite.setRemoteAddr("203.0.113.10");
        crossSite.addHeader("Sec-Fetch-Site", "cross-site");

        IpWhitelistController.SaveRequest saveReq = new IpWhitelistController.SaveRequest();
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                controller.save(saveReq, crossSite, new MockHttpServletResponse()));
        assertEquals(403, ex.getRawStatusCode());
    }

    private static MockHttpServletRequest sameOriginRequest(String forwardedIp) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        req.setLocalPort(9857);
        req.addHeader("X-Forwarded-For", forwardedIp);
        req.addHeader("Sec-Fetch-Site", "same-origin");
        return req;
    }
}
