package com.doubledimple.ociserver.service.login;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.ObjectUtil;
import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.dao.entity.SystemConfig;
import com.doubledimple.dao.repository.LoginUserRepository;
import com.doubledimple.dao.repository.SystemConfigRepository;
import com.doubledimple.ocicommon.enums.LoginTypeEnum;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.pojo.request.PasswordUpdateRequest;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.transaction.Transactional;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_MALICIOUS_LOGIN_TEMPLATE_V_2;
import static com.doubledimple.ocicommon.utils.IpUtils.getClientIpAddress;
import static com.doubledimple.ociserver.utils.PingUtil.getCurrentPublicIpAndAddress;

@Service
@Transactional
@Slf4j
public class LoginUserService {

    private static final String FIRST_USER_INITIALIZED_KEY = "auth.first-user.initialized";
    public static final String DEFAULT_LOG_DISPLAY_NAME = "云端访客";
    private static final int MAX_NICKNAME_LENGTH = 32;
    private static final String[] RANDOM_ALIAS_PREFIXES = {
            "云端行者", "星海领航", "极光守望", "沧澜漫步", "流云执掌",
            "星辰护卫", "青岚巡航", "曦光使者", "浮光掠影", "苍穹守夜",
            "凌霄旅人", "微风栖客", "碧落游侠", "天际观测", "云帆远航"
    };
    private static final java.security.SecureRandom RANDOM_ALIAS_GEN = new java.security.SecureRandom();
    private final java.util.concurrent.ConcurrentHashMap<String, String> ephemeralDisplayNames =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> RESERVED_FIRST_USER_NAMES = new HashSet<>(Arrays.asList(
            "root", "admin", "administrator", "superadmin", "superuser", "system", "guest", "test", "user"));
    private static final String ALREADY_INITIALIZED = "系统已完成首次注册，不能再创建第二个初始账号";
    /** Pre-computed BCrypt hash used when username is unknown to equalize response timing. */
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoOHi6M1sM1h6W0t5rB6Z/fM9aJ0w3.1cK";

    @Resource
    private LoginUserRepository loginUserRepository;

    @Resource
    private SystemConfigRepository systemConfigRepository;

    @Resource
    private PasswordEncoder passwordEncoder;

    @Resource
    MessageFactory messageFactory;

    /**
     * 验证用户名和密码，返回 LoginUser（失败抛异常）
     */
    public LoginUser validateCredentials(String username, String password) {
        Optional<LoginUser> found = loginUserRepository.findByUsername(username);
        if (!found.isPresent()) {
            if (passwordEncoder != null && password != null) {
                try {
                    passwordEncoder.matches(password, DUMMY_PASSWORD_HASH);
                } catch (Exception ignored) {
                }
            }
            throw new CredentialValidationException(true);
        }
        LoginUser user = found.get();

        if (!passwordEncoder.matches(password, user.getPassword())) {
            log.warn("用户 [{}] 密码验证失败", resolveLogDisplayName(user));
            throw new CredentialValidationException(false);
        }

        return user;
    }

    /**
     * 获取用户已配置的昵称（未配置时返回空字符串）
     */
    public String getNickname(String username) {
        if (!StringUtils.hasText(username)) {
            return "";
        }
        return loginUserRepository.findByUsername(username)
                .map(LoginUser::getNickname)
                .map(String::trim)
                .filter(StringUtils::hasText)
                .orElse("");
    }

    /**
     * 解析日志、审计记录与界面展示名称：优先返回用户自定义昵称；未配置时返回随机代号，绝不回退暴露登录用户名。
     */
    public String resolveLogDisplayName(LoginUser user) {
        if (user == null) {
            return generateRandomAlias();
        }
        String nick = user.getNickname();
        if (StringUtils.hasText(nick)) {
            String trimmed = nick.trim();
            if (!trimmed.equalsIgnoreCase(user.getUsername())) {
                return trimmed;
            }
        }
        String cacheKey = user.getId() != null ? "id:" + user.getId() : "u:" + String.valueOf(user.getUsername());
        return ephemeralDisplayNames.computeIfAbsent(cacheKey, k -> generateRandomAlias());
    }

    /**
     * 按登录用户名解析日志与界面展示名称（绝不回退暴露登录用户名）。
     */
    public String resolveLogDisplayName(String username) {
        if (!StringUtils.hasText(username)) {
            return generateRandomAlias();
        }
        try {
            return loginUserRepository.findByUsername(username)
                    .map(this::resolveLogDisplayName)
                    .orElseGet(() -> ephemeralDisplayNames.computeIfAbsent("raw:" + username, k -> generateRandomAlias()));
        } catch (Exception e) {
            return ephemeralDisplayNames.computeIfAbsent("raw:" + username, k -> generateRandomAlias());
        }
    }

    public static String generateRandomAlias() {
        String prefix = RANDOM_ALIAS_PREFIXES[RANDOM_ALIAS_GEN.nextInt(RANDOM_ALIAS_PREFIXES.length)];
        int suffix = 1000 + RANDOM_ALIAS_GEN.nextInt(9000);
        return prefix + "-" + suffix;
    }

    /**
     * 更新当前登录用户的展示昵称（留空可清除；不能与登录用户名相同）
     */
    public String updateNickname(String currentUsername, String nickname) {
        LoginUser user = loginUserRepository.findByUsername(currentUsername)
                .orElseThrow(() -> new AccountValidationException("invalidInput", "当前账号不存在"));
        String trimmed = nickname == null ? "" : nickname.trim();
        if (trimmed.length() > MAX_NICKNAME_LENGTH) {
            throw new AccountValidationException("invalidInput", "用户昵称长度不能超过 " + MAX_NICKNAME_LENGTH + " 个字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new AccountValidationException("invalidInput", "用户昵称不能包含控制字符");
            }
        }
        if (StringUtils.hasText(trimmed) && trimmed.equalsIgnoreCase(user.getUsername())) {
            throw new AccountValidationException("nicknameSameAsUsername", "用户昵称不能与登录用户名相同，避免在日志中暴露登录账号");
        }
        user.setNickname(StringUtils.hasText(trimmed) ? trimmed : null);
        loginUserRepository.save(user);
        return trimmed;
    }

    /**
     * 根据用户名查找用户（内部使用）
     */
    public LoginUser findByUsername(String username) {
        return loginUserRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("用户不存在"));
    }

    public boolean isFirstTimeDeployment() {
        return !existsAnyUser();
    }

    public void registerFirstUser(String username, String password) {
        if (!isFirstTimeDeployment()) {
            throw new FirstRegistrationException(ALREADY_INITIALIZED);
        }
        if (!StringUtils.hasText(username)) {
            throw new FirstRegistrationException("用户名不能为空");
        }
        String trimmedUsername = username.trim();
        String normalizedUsername = Normalizer.normalize(trimmedUsername, Normalizer.Form.NFKC)
                .trim().toLowerCase(Locale.ROOT);
        if (!StringUtils.hasText(normalizedUsername)) {
            throw new FirstRegistrationException("用户名不能为空");
        }
        if (RESERVED_FIRST_USER_NAMES.contains(normalizedUsername)
                || normalizedUsername.matches("(?:admin|root)[0-9]+")) {
            throw new FirstRegistrationException("请使用专属用户名，不能使用 root、admin 等常见默认用户名及其纯数字后缀");
        }
        if (!StringUtils.hasText(password)) {
            throw new FirstRegistrationException("密码不能为空");
        }

        // The unique config_key is a persistent claim shared by concurrent requests/processes.
        // Flush it before creating the user; both writes roll back together if registration fails.
        SystemConfig initialized = new SystemConfig();
        initialized.setKey(FIRST_USER_INITIALIZED_KEY);
        initialized.setValue("true");
        initialized.setEnabled(true);
        try {
            systemConfigRepository.saveAndFlush(initialized);
        } catch (DataIntegrityViolationException e) {
            throw new FirstRegistrationException(ALREADY_INITIALIZED);
        }

        LoginUser user = new LoginUser();
        user.setUsername(trimmedUsername);
        user.setPassword(passwordEncoder.encode(password));
        user.setFirstUser(true);
        user.setLoginType(LoginTypeEnum.LOCAL);
        loginUserRepository.save(user);
    }

    public void updateUser(String currentUsername, String newUsername, String newPassword) {
        LoginUser user = loginUserRepository.findByUsername(currentUsername)
                .orElseThrow(() -> new RuntimeException("用户不存在"));

        if (newUsername != null && !newUsername.equals(currentUsername)) {
            if (loginUserRepository.existsByUsername(newUsername)) {
                throw new RuntimeException("Username already exists");
            }
            user.setUsername(newUsername);
        }

        if (newPassword != null) {
            user.setPassword(passwordEncoder.encode(newPassword));
        }

        loginUserRepository.save(user);
    }

    public LoginUser registerThirdPartyUser(String externalId, String username, LoginTypeEnum loginType) {
        Optional<LoginUser> existingUser = loginUserRepository
                .findByExternalIdAndLoginType(externalId, loginType);

        if (existingUser.isPresent()) {
            LoginUser user = existingUser.get();
            user.setLastLoginAt(LocalDateTime.now());
            return loginUserRepository.save(user);
        }

        LoginUser newUser = new LoginUser();
        String suffix = "_" + loginType.name().toLowerCase();
        newUser.setUsername(username + suffix);
        newUser.setExternalId(externalId);
        newUser.setPassword(passwordEncoder.encode(UUID.randomUUID().toString()));
        newUser.setLoginType(loginType);

        return loginUserRepository.save(newUser);
    }

    public boolean existsAnyUser() {
        return loginUserRepository.count() > 0 || systemConfigRepository.existsByKey(FIRST_USER_INITIALIZED_KEY);
    }

    public boolean updatePassword(PasswordUpdateRequest request, HttpServletRequest httpServletRequest) {
        String currentUsername = StpUtil.getLoginIdAsString();
        LoginUser user = loginUserRepository.findByUsername(currentUsername)
                .orElseThrow(() -> {
                    log.warn("登录账号不存在，验证失败");
                    final String clientIp = getClientIpAddress(httpServletRequest).replace('.', '_');
                    messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplateText(
                            String.format(MESSAGE_MALICIOUS_LOGIN_TEMPLATE_V_2,
                                    getCurrentPublicIpAndAddress(httpServletRequest), currentUsername, clientIp, clientIp));
                    return new RuntimeException("用户名或密码错误");
                });

        if (request.getCurrentPassword() == null
                || !passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            throw new AccountValidationException("currentPasswordIncorrect", "当前密码不正确");
        }

        boolean changed = false;
        if (StringUtils.hasText(request.getNewUsername())
                && !request.getNewUsername().equals(user.getUsername())) {
            String candidateUsername = request.getNewUsername().trim();
            String configuredTenancy = systemConfigRepository.findByKey("security.login.tenancy.name")
                    .map(SystemConfig::getValue)
                    .map(String::trim)
                    .orElse("");
            if (StringUtils.hasText(configuredTenancy) && candidateUsername.equalsIgnoreCase(configuredTenancy)) {
                throw new AccountValidationException("usernameSameAsTenancy", "新用户名不能与登录租户门禁名称相同");
            }
            if (loginUserRepository.existsByUsername(candidateUsername)) {
                throw new AccountValidationException("usernameExists", "新用户名已存在");
            }
            user.setUsername(candidateUsername);
            if (StringUtils.hasText(user.getNickname()) && candidateUsername.equalsIgnoreCase(user.getNickname().trim())) {
                user.setNickname(null);
            }
            changed = true;
        }

        if (StringUtils.hasText(request.getNewPassword())) {
            if (!ObjectUtil.equals(request.getNewPassword(), request.getCurrentPassword())) {
                user.setPassword(passwordEncoder.encode(request.getNewPassword()));
                changed = true;
            }
        }
        if (changed) {
            loginUserRepository.save(user);
        }
        return changed;
    }

    /** The failure kind is internal; the response never reveals whether an account exists. */
    public static final class CredentialValidationException extends RuntimeException {
        private final boolean unknownUsername;

        private CredentialValidationException(boolean unknownUsername) {
            super("用户名或密码错误");
            this.unknownUsername = unknownUsername;
        }

        public boolean isUnknownUsername() {
            return unknownUsername;
        }
    }

    /** Only locally authored validation messages may leave the public first-registration endpoint. */
    public static final class FirstRegistrationException extends RuntimeException {
        private FirstRegistrationException(String message) {
            super(message);
        }
    }

    /** Only these explicit checks run before any account entity mutation. */
    public static final class AccountValidationException extends RuntimeException {
        private final String errorKey;

        private AccountValidationException(String errorKey, String message) {
            super(message);
            this.errorKey = errorKey;
        }

        public String getErrorKey() {
            return errorKey;
        }
    }
}
