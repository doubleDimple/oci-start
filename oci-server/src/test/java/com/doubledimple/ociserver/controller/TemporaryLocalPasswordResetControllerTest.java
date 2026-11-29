package com.doubledimple.ociserver.controller;

/**
 * [TEMP_RESET_PWD] 配套单元测试（随 TemporaryLocalPasswordResetController 一同默认注释关闭）。
 */
/*
import com.doubledimple.dao.entity.BanRecord;
import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.dao.repository.BanRecordRepository;
import com.doubledimple.dao.repository.LoginFailureStateRepository;
import com.doubledimple.dao.repository.LoginUserRepository;
import com.doubledimple.ociserver.service.login.GlobalLoginGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TemporaryLocalPasswordResetControllerTest {

    private LoginUserRepository loginUserRepository;
    private BCryptPasswordEncoder passwordEncoder;
    private GlobalLoginGuard globalLoginGuard;
    private BanRecordRepository banRecordRepository;
    private LoginFailureStateRepository failureStateRepository;
    private TemporaryLocalPasswordResetController controller;

    @BeforeEach
    void setUp() {
        loginUserRepository = mock(LoginUserRepository.class);
        passwordEncoder = new BCryptPasswordEncoder();
        globalLoginGuard = mock(GlobalLoginGuard.class);
        banRecordRepository = mock(BanRecordRepository.class);
        failureStateRepository = mock(LoginFailureStateRepository.class);

        controller = new TemporaryLocalPasswordResetController();
        ReflectionTestUtils.setField(controller, "loginUserRepository", loginUserRepository);
        ReflectionTestUtils.setField(controller, "passwordEncoder", passwordEncoder);
        ReflectionTestUtils.setField(controller, "globalLoginGuard", globalLoginGuard);
        ReflectionTestUtils.setField(controller, "banRecordRepository", banRecordRepository);
        ReflectionTestUtils.setField(controller, "loginFailureStateRepository", failureStateRepository);
    }

    @Test
    void rejectsNonLoopbackAndProxiedRequests() {
        MockHttpServletRequest remote = new MockHttpServletRequest();
        remote.setRemoteAddr("203.0.113.10");
        ResponseEntity<Map<String, Object>> remoteResp = controller.resetPassword(
                validBody(), remote, new MockHttpServletResponse());
        assertEquals(403, remoteResp.getStatusCodeValue());

        MockHttpServletRequest proxied = loopbackRequest();
        proxied.addHeader("X-Forwarded-For", "203.0.113.10");
        ResponseEntity<Map<String, Object>> proxiedResp = controller.resetPassword(
                validBody(), proxied, new MockHttpServletResponse());
        assertEquals(403, proxiedResp.getStatusCodeValue());
        verify(globalLoginGuard, never()).clearGlobalLock();
    }

    @Test
    void resetsSingleAdminPasswordReturnsUsernameClearsGlobalLockAndSelfDisables() {
        LoginUser user = new LoginUser();
        user.setUsername("myadmin");
        user.setPassword(passwordEncoder.encode("OldPassword1"));
        when(loginUserRepository.findAll()).thenReturn(Collections.singletonList(user));

        BanRecord ban = new BanRecord();
        ban.setIpAddress("203.0.113.10");
        ban.setStatus(1);
        when(banRecordRepository.findAll()).thenReturn(Collections.singletonList(ban));

        TemporaryLocalPasswordResetController.LocalResetRequest body = validBody();
        body.setUnbanAll(true);

        ResponseEntity<Map<String, Object>> ok = controller.resetPassword(
                body, loopbackRequest(), new MockHttpServletResponse());
        assertEquals(200, ok.getStatusCodeValue());
        assertEquals("myadmin", ok.getBody().get("username"));
        assertEquals(true, ok.getBody().get("globalLockCleared"));
        assertEquals(1, ok.getBody().get("unbannedAllRecords"));
        assertTrue(passwordEncoder.matches("NewStrongPass99!", user.getPassword()));
        verify(loginUserRepository, times(1)).save(user);
        verify(globalLoginGuard, times(1)).clearGlobalLock();
        assertEquals(0, ban.getStatus());

        ResponseEntity<Map<String, Object>> second = controller.resetPassword(
                body, loopbackRequest(), new MockHttpServletResponse());
        assertEquals(410, second.getStatusCodeValue());
        assertThat(String.valueOf(second.getBody().get("message"))).contains("自动失效");
    }

    private static MockHttpServletRequest loopbackRequest() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        return req;
    }

    private static TemporaryLocalPasswordResetController.LocalResetRequest validBody() {
        TemporaryLocalPasswordResetController.LocalResetRequest req = new TemporaryLocalPasswordResetController.LocalResetRequest();
        req.setNewPassword("NewStrongPass99!");
        return req;
    }
}
*/
