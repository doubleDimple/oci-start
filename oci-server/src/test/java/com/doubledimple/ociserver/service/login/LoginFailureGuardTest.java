package com.doubledimple.ociserver.service.login;

import com.doubledimple.dao.entity.BanRecord;
import com.doubledimple.dao.entity.LoginFailureState;
import com.doubledimple.dao.repository.BanRecordRepository;
import com.doubledimple.dao.repository.LoginFailureStateRepository;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.pojo.request.LoginSecurityConfig;
import com.doubledimple.ociserver.service.LoginAttemptService;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.message.MessageService;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import com.doubledimple.ociserver.service.security.LoginIpTransactions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LoginFailureGuardTest {
    private static final String CLIENT_IP = "203.0.113.42";

    private final Map<String, LoginFailureState> failures = new HashMap<>();
    private final Map<String, BanRecord> bans = new HashMap<>();

    private MessageService telegramService;
    private LoginAttemptService attemptService;
    private LoginFailureGuard guard;

    @BeforeEach
    void setup() {
        LoginFailureStateRepository failureRepository = mock(LoginFailureStateRepository.class);
        BanRecordRepository banRepository = mock(BanRecordRepository.class);
        LoginIpTransactions transactions = mock(LoginIpTransactions.class);
        doAnswer(invocation -> {
            String ip = invocation.getArgument(0);
            Function<String, Object> operation = invocation.getArgument(1);
            return operation.apply(LoginIpTransactions.normalizeIp(ip));
        }).when(transactions).execute(anyString(), any());
        when(failureRepository.findById(anyString())).thenAnswer(invocation ->
                Optional.ofNullable(failures.get(invocation.getArgument(0))));
        when(failureRepository.save(any(LoginFailureState.class))).thenAnswer(invocation -> {
            LoginFailureState state = invocation.getArgument(0);
            failures.put(state.getIpAddress(), state);
            return state;
        });
        doAnswer(invocation -> {
            LoginFailureState state = invocation.getArgument(0);
            failures.remove(state.getIpAddress());
            return null;
        }).when(failureRepository).delete(any(LoginFailureState.class));
        when(banRepository.findTopByIpAddressAndStatusOrderByIdDesc(anyString(), eq(1)))
                .thenAnswer(invocation -> bans.get(invocation.getArgument(0)));
        when(banRepository.save(any(BanRecord.class))).thenAnswer(invocation -> {
            BanRecord ban = invocation.getArgument(0);
            bans.put(ban.getIpAddress(), ban);
            return ban;
        });

        MessageFactory messageFactory = mock(MessageFactory.class);
        telegramService = mock(MessageService.class);
        when(messageFactory.getType(MessageEnum.TELEGRAM)).thenReturn(telegramService);

        guard = new LoginFailureGuard();
        attemptService = new LoginAttemptService(failureRepository, banRepository, transactions);
        ReflectionTestUtils.setField(guard, "loginAttemptService", attemptService);
        ReflectionTestUtils.setField(guard, "messageFactory", messageFactory);
        ReflectionTestUtils.setField(guard, "notificationExecutor", (Executor) Runnable::run);
    }

    @Test
    void tenancyFailedReportsEnteredTenancyNameAndBansAfterTwoAttempts() {
        guard.tenancyFailed(CLIENT_IP, "wrong-tenant<1>");

        ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
        verify(telegramService).sendMessageTemplateText(messageCaptor.capture());
        String firstAlert = messageCaptor.getValue();
        assertTrue(firstAlert.contains("输入租户名：wrong-tenant&lt;1&gt;"));
        assertTrue(firstAlert.contains("原因：租户名称错误"));
        assertTrue(firstAlert.contains("本次计数：1/2"));
        assertFalse(firstAlert.contains("tenancy-gate"));
        assertFalse(firstAlert.contains("用户名不存在"));

        assertThrows(IpBannedException.class, () -> guard.tenancyFailed(CLIENT_IP, "another-wrong"));

        BanRecord ban = bans.get(CLIENT_IP);
        assertNotNull(ban);
        assertEquals("租户名称错误累计达到2次，自动封禁来源IP", ban.getReason());
    }

    @Test
    void tenancyGateBlockedReportsEndpointAndUnverifiedReason() {
        guard.tenancyGateBlocked(CLIENT_IP, "POST /perform_login");

        ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
        verify(telegramService).sendMessageTemplateText(messageCaptor.capture());
        String firstAlert = messageCaptor.getValue();
        assertTrue(firstAlert.contains("请求接口：POST /perform_login"));
        assertTrue(firstAlert.contains("原因：未通过租户验证"));
        assertTrue(firstAlert.contains("本次计数：1/2"));
        assertFalse(firstAlert.contains("tenancy-gate"));
        assertFalse(firstAlert.contains("用户名不存在"));

        assertThrows(IpBannedException.class, () -> guard.tenancyGateBlocked(CLIENT_IP, "GET /api/github/login/url"));

        BanRecord ban = bans.get(CLIENT_IP);
        assertNotNull(ban);
        assertEquals("未通过租户验证累计达到2次，自动封禁来源IP", ban.getReason());
    }

    @Test
    void credentialFailureRetainsUsernameAndReasonFormatting() {
        guard.failed(CLIENT_IP, "alice", true);

        ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
        verify(telegramService).sendMessageTemplateText(messageCaptor.capture());
        String alert = messageCaptor.getValue();
        assertTrue(alert.contains("用户名：alice"));
        assertTrue(alert.contains("原因：用户名不存在"));
    }

    @Test
    void configuredSecurityQuestionLocksBeforeBanAndUnlocksOnCorrectAnswer() {
        SystemConfigService configService = mock(SystemConfigService.class);
        LoginSecurityConfig policy = new LoginSecurityConfig();
        policy.setTenancyMaxFailures(3);
        policy.setCredentialMaxFailures(4);
        policy.setSecurityQuestionMaxFailures(2);
        policy.setSecurityQuestion("我的第一只宠物叫什么？");
        policy.setHasSecurityAnswer(true);
        when(configService.getLoginSecurityConfig()).thenReturn(policy);
        when(configService.isCredentialMaxFailuresConfigured()).thenReturn(true);
        when(configService.verifySecurityQuestionAnswer("旺财")).thenReturn(true);
        when(configService.verifySecurityQuestionAnswer(argThat(a -> !"旺财".equals(a)))).thenReturn(false);
        ReflectionTestUtils.setField(attemptService, "systemConfigService", configService);

        guard.tenancyFailed(CLIENT_IP, "bad-1");
        guard.tenancyFailed(CLIENT_IP, "bad-2");
        SecurityQuestionRequiredException locked = assertThrows(SecurityQuestionRequiredException.class,
                () -> guard.tenancyFailed(CLIENT_IP, "bad-3"));
        assertEquals("我的第一只宠物叫什么？", locked.getQuestion());
        assertEquals(2, locked.getRemainingAttempts());
        assertFalse(bans.containsKey(CLIENT_IP));

        assertThrows(SecurityQuestionRequiredException.class,
                () -> guard.assertNotSecurityQuestionLocked(CLIENT_IP));

        LoginAttemptService.SecurityQuestionVerifyResult wrong = guard.verifySecurityQuestion(CLIENT_IP, "错误答案");
        assertFalse(wrong.isUnlocked());
        assertEquals(1, wrong.getRemainingAttempts());
        assertFalse(bans.containsKey(CLIENT_IP));

        LoginAttemptService.SecurityQuestionVerifyResult ok = guard.verifySecurityQuestion(CLIENT_IP, "旺财");
        assertTrue(ok.isUnlocked());
        assertDoesNotThrow(() -> guard.assertNotSecurityQuestionLocked(CLIENT_IP));
        assertFalse(failures.containsKey(CLIENT_IP));
    }

    @Test
    void exceedingSecurityQuestionAttemptsEscalatesToIpBan() {
        SystemConfigService configService = mock(SystemConfigService.class);
        LoginSecurityConfig policy = new LoginSecurityConfig();
        policy.setCredentialMaxFailures(2);
        policy.setSecurityQuestionMaxFailures(2);
        policy.setSecurityQuestion("暗号是什么？");
        policy.setHasSecurityAnswer(true);
        when(configService.getLoginSecurityConfig()).thenReturn(policy);
        when(configService.isCredentialMaxFailuresConfigured()).thenReturn(true);
        when(configService.verifySecurityQuestionAnswer(anyString())).thenReturn(false);
        ReflectionTestUtils.setField(attemptService, "systemConfigService", configService);

        guard.failed(CLIENT_IP, "admin", false);
        assertThrows(SecurityQuestionRequiredException.class, () -> guard.failed(CLIENT_IP, "admin", false));

        LoginAttemptService.SecurityQuestionVerifyResult firstWrong = guard.verifySecurityQuestion(CLIENT_IP, "guess-1");
        assertFalse(firstWrong.isUnlocked());
        assertEquals(1, firstWrong.getRemainingAttempts());

        assertThrows(IpBannedException.class, () -> guard.verifySecurityQuestion(CLIENT_IP, "guess-2"));
        BanRecord ban = bans.get(CLIENT_IP);
        assertNotNull(ban);
        assertEquals("自定义安全问题验证失败累计达到2次，自动封禁来源IP", ban.getReason());
    }
}
