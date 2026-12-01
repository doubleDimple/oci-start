package com.doubledimple.ociserver.service.login;

import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.dao.repository.LoginUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LoginUserNicknameTest {

    @Test
    void resolveLogDisplayNameUsesNicknameAndFallsBackToRandomAliasWithoutLeakingUsername() {
        LoginUserRepository repo = mock(LoginUserRepository.class);
        LoginUserService service = new LoginUserService();
        ReflectionTestUtils.setField(service, "loginUserRepository", repo);

        LoginUser withNick = new LoginUser();
        withNick.setId(1L);
        withNick.setUsername("secret_admin_login");
        withNick.setNickname("运维小助手");
        when(repo.findByUsername("secret_admin_login")).thenReturn(Optional.of(withNick));
        assertEquals("运维小助手", service.resolveLogDisplayName("secret_admin_login"));

        LoginUser withoutNick = new LoginUser();
        withoutNick.setId(2L);
        withoutNick.setUsername("secret_admin_2");
        withoutNick.setNickname(null);
        when(repo.findByUsername("secret_admin_2")).thenReturn(Optional.of(withoutNick));
        String aliasFirst = service.resolveLogDisplayName("secret_admin_2");
        String aliasSecond = service.resolveLogDisplayName("secret_admin_2");
        assertNotNull(aliasFirst);
        assertFalse(aliasFirst.toLowerCase().contains("secret_admin_2"));
        assertTrue(aliasFirst.matches(".+-\\d{4}"));
        assertEquals(aliasFirst, aliasSecond);

        LoginUser collidingNick = new LoginUser();
        collidingNick.setId(3L);
        collidingNick.setUsername("secret_admin_3");
        collidingNick.setNickname("SECRET_ADMIN_3");
        String collidingAlias = service.resolveLogDisplayName(collidingNick);
        assertFalse(collidingAlias.toLowerCase().contains("secret_admin_3"));
        assertTrue(collidingAlias.matches(".+-\\d{4}"));
    }

    @Test
    void updateNicknameRejectsLoginUsernameAndPersistsValidValue() {
        LoginUserRepository repo = mock(LoginUserRepository.class);
        LoginUserService service = new LoginUserService();
        ReflectionTestUtils.setField(service, "loginUserRepository", repo);

        LoginUser user = new LoginUser();
        user.setUsername("real_login_id");
        when(repo.findByUsername("real_login_id")).thenReturn(Optional.of(user));

        LoginUserService.AccountValidationException sameErr = assertThrows(
                LoginUserService.AccountValidationException.class,
                () -> service.updateNickname("real_login_id", "REAL_LOGIN_ID")
        );
        assertEquals("nicknameSameAsUsername", sameErr.getErrorKey());

        String saved = service.updateNickname("real_login_id", "  值班管理员  ");
        assertEquals("值班管理员", saved);
        assertEquals("值班管理员", user.getNickname());
        verify(repo).save(user);

        String cleared = service.updateNickname("real_login_id", "   ");
        assertEquals("", cleared);
        assertNull(user.getNickname());
    }
}
