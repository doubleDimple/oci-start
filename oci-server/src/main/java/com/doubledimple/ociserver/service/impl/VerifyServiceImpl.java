package com.doubledimple.ociserver.service.impl;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.LoginUserRepository;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.pojo.request.BarkConfig;
import com.doubledimple.ociserver.pojo.request.FeishuConfig;
import com.doubledimple.ociserver.pojo.request.MfaConfig;
import com.doubledimple.ociserver.pojo.request.MfaConfigRequest;
import com.doubledimple.ociserver.service.login.LoginUserService;
import com.doubledimple.ociserver.service.login.LoginFailureGuard;
import com.doubledimple.ociserver.service.security.ExportVerificationGuard;
import com.doubledimple.ociserver.service.login.GlobalLoginGuard;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import com.doubledimple.ociserver.pojo.request.DingTalkConfig;
import com.doubledimple.ociserver.pojo.request.TelegramConfig;
import com.doubledimple.ociserver.service.VerifyService;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_CONFIG_STOP_INSTANCE_TEMPLATE;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_DATA_EXPORT_CODE_TEMPLATE;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_MALICIOUS_LOGIN_TEMPLATE_V_2;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_NEW_PASSWORD_TEMPLATE;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_PASSWORD_RESET_CODE_TEMPLATE;
import static com.doubledimple.ocicommon.utils.IpUtils.getClientIpAddress;
import static com.doubledimple.ociserver.utils.PingUtil.getCurrentPublicIpAndAddress;


/**
 * @author doubleDimple
 * @date 2024:12:01日 00:40
 */
@Service
@Slf4j
public class VerifyServiceImpl implements VerifyService {

    private static final String VERIFICATION_CODE_PREFIX = "terminate_verify_";
    private static final String VERIFICATION_CODE_LOGIN_PREFIX = "terminate_verify_login_";
    private static final String ALPHANUMERIC_CODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int ALPHANUMERIC_CODE_LENGTH = 8;
    private static final SecureRandom ALPHANUMERIC_CODE_RANDOM = new SecureRandom();

    // 密码重置验证码前缀
    private static final String VERIFICATION_CODE_RESET_PREFIX = "reset_verify_";
    // 重置token前缀
    private static final String RESET_TOKEN_PREFIX = "reset_token_";

    private static final String VERIFICATION_CODE_EXPORT_PREFIX = "export_verify_";

    private static final int CODE_EXPIRE_MINUTES = 5;
    // 重置token过期时间（5分钟）
    private static final int TOKEN_EXPIRE_MINUTES = 3;


    private Cache<String, String> verificationCodeCache;

    // 新增：重置token缓存
    private Cache<String, String> resetTokenCache;


    @Resource
    private TenantRepository tenantRepository;

    @Resource
    private OracleInstanceDetailRepository oracleInstanceDetailRepository;

    @Resource
    private MessageFactory messageFactory;

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    private LoginUserRepository loginUserRepository;

    @Resource
    private LoginUserService loginUserService;

    @Resource
    private LoginFailureGuard loginFailureGuard;

    @Resource
    private ExportVerificationGuard exportVerificationGuard;

    @Resource
    private GlobalLoginGuard globalLoginGuard;

    @PostConstruct
    public void init() {
        // 初始化Guava Cache，设置5分钟过期时间
        verificationCodeCache = CacheBuilder.newBuilder()
                .expireAfterWrite(CODE_EXPIRE_MINUTES, TimeUnit.MINUTES)
                .build();

        // 新增：初始化重置token缓存，设置10分钟过期时间
        resetTokenCache = CacheBuilder.newBuilder()
                .expireAfterWrite(TOKEN_EXPIRE_MINUTES, TimeUnit.MINUTES)
                .build();
    }


    /**
     * 生成验证码
     * @return
     */
    @Override
    public String generateVerificationCode() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            code.append(ALPHANUMERIC_CODE_RANDOM.nextInt(10));
        }
        return code.toString();
    }

    private static String generateAlphanumericVerificationCode() {
        // Rejection sampling keeps all eight-character codes containing both classes equally likely.
        while (true) {
            char[] code = new char[ALPHANUMERIC_CODE_LENGTH];
            boolean hasLetter = false;
            boolean hasDigit = false;
            for (int i = 0; i < code.length; i++) {
                char value = ALPHANUMERIC_CODE_ALPHABET.charAt(ALPHANUMERIC_CODE_RANDOM.nextInt(ALPHANUMERIC_CODE_ALPHABET.length()));
                code[i] = value;
                hasLetter |= value >= 'A' && value <= 'Z';
                hasDigit |= value >= '0' && value <= '9';
            }
            if (hasLetter && hasDigit) return new String(code);
        }
    }

    @Override
    public void sendVerifyCodeForInstance(String instanceId) {
        String verificationCode = generateVerificationCode();
        String cacheKey = VERIFICATION_CODE_PREFIX + instanceId;
        verificationCodeCache.put(cacheKey, verificationCode);
        InstanceDetails instanceDetails = oracleInstanceDetailRepository.findById(Long.valueOf(instanceId)).get();
        long tenantId = instanceDetails.getTenantId();
        Tenant tenant = tenantRepository.findById(tenantId).get();

        try {
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_CONFIG_STOP_INSTANCE_TEMPLATE,tenant.getUserName(),instanceDetails.getDisplayName(),verificationCode));
        } catch (Exception e) {
            log.error("消息发送失败，异常类型:{}", e.getClass().getSimpleName());
        }
    }

    @Override
    public void checkCodeForInstance(String instanceId, String verificationCode) {
        // 从Guava Cache中获取验证码
        String cacheKey = VERIFICATION_CODE_PREFIX + instanceId;
        String savedCode = verificationCodeCache.getIfPresent(cacheKey);

        if (savedCode == null) {
            throw new IllegalStateException("验证码已过期，请重新获取");
        }

        if (!savedCode.equals(verificationCode)) {
            throw new IllegalStateException("验证码错误");
        }

        // 验证通过后立即删除验证码
        verificationCodeCache.invalidate(cacheKey);

    }

    @Override
    public boolean isMessageEnabled() {
        boolean flag = false;
        // 获取Telegram配置
        TelegramConfig telegramConfig = systemConfigService.getTelegramConfig();
        // 获取钉钉配置
        DingTalkConfig dingTalkConfig = systemConfigService.getDingTalkConfig();
        //bark配置
        BarkConfig barkConfig = systemConfigService.getBarkConfig();

        FeishuConfig feishuConfig = systemConfigService.getFeishuConfig();

        if (null != telegramConfig && telegramConfig.isEnabled()){
            flag = true;
        }

        if (null != dingTalkConfig && dingTalkConfig.isEnabled()){
            flag = true;
        }

        if (null != barkConfig && barkConfig.isEnabled()){
            flag = true;
        }

        if (null != feishuConfig && feishuConfig.isEnabled()){
            flag = true;
        }
        return flag;
    }

    private String displayNameForLog(LoginUser user) {
        if (loginUserService != null) {
            return loginUserService.resolveLogDisplayName(user);
        }
        if (user != null && org.springframework.util.StringUtils.hasText(user.getNickname())
                && !user.getNickname().trim().equalsIgnoreCase(user.getUsername())) {
            return user.getNickname().trim();
        }
        return LoginUserService.generateRandomAlias();
    }

    private String displayNameForLog(String username) {
        if (loginUserService != null) {
            return loginUserService.resolveLogDisplayName(username);
        }
        return LoginUserService.generateRandomAlias();
    }

    @Override
    public void sendVerificationCodeForLogin(String username,HttpServletRequest  request) {
        globalLoginGuard.assertAllowed();
        String clientIp = loginFailureGuard.assertAllowed(request);
        loginFailureGuard.assertNotSecurityQuestionLocked(clientIp);
        if (systemConfigService != null && !isMessageEnabled()) {
            throw new MessageLoginDisabledException("消息验证码登录未启用");
        }
        Optional<LoginUser> loginUserOptional = loginUserRepository.findByUsername(username);
        if (!loginUserOptional.isPresent()){
            GlobalLoginGuard.LoginGuardException globalFailure = null;
            try {
                globalLoginGuard.recordCredentialFailure();
            } catch (GlobalLoginGuard.LoginGuardException failure) {
                globalFailure = failure;
            }
            try {
                loginFailureGuard.failed(clientIp, username, true);
            } catch (com.doubledimple.ociserver.config.exception.IpBannedException
                    | com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException failure) {
                if (globalFailure != null) throw globalFailure;
                throw failure;
            }
            if (globalFailure != null) throw globalFailure;
            throw new UnknownLoginUserException("用户名或密码错误");
        }
        // 登录及敏感导出使用八位大写字母和数字；MFA、密码重置等用途保留原格式。
        String verificationCode = generateAlphanumericVerificationCode();
        log.info("用户 [{}] 已生成登录验证码", displayNameForLog(loginUserOptional.get()));
        // 将验证码存入Guava Cache
        String cacheKey = VERIFICATION_CODE_LOGIN_PREFIX + username;
        verificationCodeCache.put(cacheKey, verificationCode);

        try {
            messageFactory.getType(MessageEnum.TELEGRAM).sendVerificationCodeMessage(username,verificationCode);
        } catch (Exception e) {
            log.error("消息发送失败，异常类型:{}", e.getClass().getSimpleName());
        }
    }

    /** Thrown when message verification login is disabled so callers fail before user lookup. */
    public static final class MessageLoginDisabledException extends IllegalStateException {
        public MessageLoginDisabledException(String message) {
            super(message);
        }
    }

    /** Internal marker allowing HTTP layer to return a uniform anti-enumeration response. */
    public static final class UnknownLoginUserException extends IllegalStateException {
        public UnknownLoginUserException(String message) {
            super(message);
        }
    }

    @Override
    public void checkCodeForLogin(String userName, String verificationCode) {
        // 从Guava Cache中获取验证码
        String cacheKey = VERIFICATION_CODE_LOGIN_PREFIX + userName;
        String savedCode = verificationCodeCache.getIfPresent(cacheKey);

        if (savedCode == null) {
            throw new IllegalStateException("验证码已过期，请重新获取");
        }

        String normalizedCode = verificationCode == null ? "" : verificationCode.trim().toUpperCase(Locale.ROOT);
        if (!normalizedCode.matches("[A-Z0-9]{8}") || !savedCode.equals(normalizedCode)) {
            throw new IllegalStateException("验证码错误");
        }
        // 验证通过后立即删除验证码
        verificationCodeCache.invalidate(cacheKey);
    }

    /**
     * 发送密码重置验证码
     */
    @Override
    public void sendVerificationCodeForPasswordReset(String username,HttpServletRequest request) {
        // 1. 检查用户是否存在
        Optional<LoginUser> loginUserOptional = loginUserRepository.findByUsername(username);
        if (!loginUserOptional.isPresent()) {
            final String clientIpAddress = getClientIpAddress(request).replace('.', '_');
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplateText(String.format(MESSAGE_MALICIOUS_LOGIN_TEMPLATE_V_2,
                    getCurrentPublicIpAndAddress(request), username,clientIpAddress,clientIpAddress));
            throw new IllegalStateException("用户名或密码错误");
        }

        String displayName = displayNameForLog(loginUserOptional.get());
        log.info("用户 [{}] 请求密码重置验证码", displayName);

        // 2. 检查发送频率限制（可选，防止频繁发送）
        String rateLimitKey = "reset_rate_limit_" + username;
        String lastSendTime = verificationCodeCache.getIfPresent(rateLimitKey);
        if (lastSendTime != null) {
            throw new IllegalStateException("请稍后再试，不要频繁发送验证码");
        }

        // 3. 生成6位随机验证码
        String verificationCode = generateVerificationCode();

        // 4. 将验证码存入缓存
        String cacheKey = VERIFICATION_CODE_RESET_PREFIX + username;
        verificationCodeCache.put(cacheKey, verificationCode);

        // 5. 设置发送频率限制（1分钟）
        verificationCodeCache.put(rateLimitKey, String.valueOf(System.currentTimeMillis()));

        // 6. 发送验证码到消息通知
        try {
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_PASSWORD_RESET_CODE_TEMPLATE,username, verificationCode));
        } catch (Exception e) {
            log.error("用户 [{}] 密码重置验证码发送失败，异常类型:{}", displayName, e.getClass().getSimpleName());
            // 发送失败，清除验证码
            verificationCodeCache.invalidate(cacheKey);
            throw new IllegalStateException("验证码发送失败，请稍后重试");
        }
    }

    /**
     * 验证密码重置验证码
     */
    @Override
    public String verifyCodeForPasswordReset(String username, String verificationCode,HttpServletRequest request) {
        // 1. 检查用户是否存在
        Optional<LoginUser> loginUserOptional = loginUserRepository.findByUsername(username);
        if (!loginUserOptional.isPresent()) {
            final String clientIpAddress = getClientIpAddress(request).replace('.', '_');
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplateText(String.format(MESSAGE_MALICIOUS_LOGIN_TEMPLATE_V_2,
                    getCurrentPublicIpAndAddress(request), username,clientIpAddress,clientIpAddress));
            throw new IllegalStateException("用户名或密码错误");
        }

        // 2. 从缓存中获取验证码
        String cacheKey = VERIFICATION_CODE_RESET_PREFIX + username;
        String savedCode = verificationCodeCache.getIfPresent(cacheKey);

        if (savedCode == null) {
            throw new IllegalStateException("验证码已过期或不存在");
        }

        if (!savedCode.equals(verificationCode)) {
            throw new IllegalStateException("验证码错误");
        }

        // 3. 验证成功，删除验证码，生成重置token
        verificationCodeCache.invalidate(cacheKey);

        String resetToken = generateResetToken();
        String tokenKey = RESET_TOKEN_PREFIX + resetToken;
        resetTokenCache.put(tokenKey, username);

        log.info("用户 [{}] 密码重置验证码验证成功，已生成重置token", displayNameForLog(loginUserOptional.get()));
        return resetToken;
    }

    /**
     * 执行密码重置
     */
    @Override
    public String resetPassword(String username, String resetToken) {
        // 1. 验证重置token
        String tokenKey = RESET_TOKEN_PREFIX + resetToken;
        String tokenUsername = resetTokenCache.getIfPresent(tokenKey);

        if (tokenUsername == null || !tokenUsername.equals(username)) {
            throw new IllegalStateException("重置凭证无效或已过期");
        }
        final String newPassword = generateSecurePassword();
        loginUserService.updateUser(username, username, newPassword);

        // 5. 删除重置token
        resetTokenCache.invalidate(tokenKey);

        //如果开启了mfa,禁用
        MfaConfig mfaConfig = systemConfigService.getMfaConfig();
        if (null != mfaConfig && mfaConfig.isEnabled()){
            MfaConfigRequest mfaConfigRequest = new MfaConfigRequest();
            mfaConfigRequest.setEnabled(Boolean.FALSE);
            mfaConfigRequest.setIssuer(mfaConfig.getIssuer());
            systemConfigService.updateMfaConfig(mfaConfigRequest);
        }

        // 6. 发送新密码到通知终端
        String displayName = displayNameForLog(username);
        try {
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_NEW_PASSWORD_TEMPLATE,username, newPassword));
            log.info("用户 [{}] 密码重置成功", displayName);
        } catch (Exception e) {
            log.error("用户 [{}] 新密码通知发送失败，异常类型:{}", displayName, e.getClass().getSimpleName());
        }

        return "";
    }

    @Override
    public MfaConfig getMfaConfig() {
        return systemConfigService.getMfaConfig();
    }

    @Override
    public void sendVerifyCodeForExport(String username, HttpServletRequest request) {
        // The stable account ID also keys the code, so changing a username cannot reset the daily limit.
        ExportCode issued = exportVerificationGuard.issueCode(username, userId -> {
            String code = generateAlphanumericVerificationCode();
            String cacheKey = VERIFICATION_CODE_EXPORT_PREFIX + userId;
            verificationCodeCache.put(cacheKey, code);
            return new ExportCode(cacheKey, code);
        });

        // Notification I/O happens after the account transaction releases its lock.
        try {
            String message = String.format(MESSAGE_DATA_EXPORT_CODE_TEMPLATE, username, issued.code);
            messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplateText(message,Boolean.FALSE);
            log.info("用户 [{}] 导出验证码已发送", displayNameForLog(username));
        } catch (Exception e) {
            // Do not erase a newer code if another request issued one while this notification was pending.
            verificationCodeCache.asMap().remove(issued.cacheKey, issued.code);
            log.error("导出验证码发送失败，异常类型:{}", e.getClass().getSimpleName());
            throw new IllegalStateException("验证码发送失败，请稍后重试");
        }
    }

    @Override
    public void checkCodeForExport(String username, String verificationCode) {
        exportVerificationGuard.verify(username, verificationCode,
                userId -> verificationCodeCache.getIfPresent(VERIFICATION_CODE_EXPORT_PREFIX + userId),
                (userId, savedCode) -> verificationCodeCache.asMap().remove(VERIFICATION_CODE_EXPORT_PREFIX + userId, savedCode));
        log.info("用户 [{}] 导出验证码校验通过", displayNameForLog(username));
    }

    private static final class ExportCode {
        private final String cacheKey;
        private final String code;

        private ExportCode(String cacheKey, String code) {
            this.cacheKey = cacheKey;
            this.code = code;
        }
    }

    /**
     * 生成重置token
     */
    private String generateResetToken() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 生成安全的随机密码
     */
    private String generateSecurePassword() {
        String chars = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";
        StringBuilder password = new StringBuilder();

        for (int i = 0; i < 12; i++) {
            password.append(chars.charAt(ALPHANUMERIC_CODE_RANDOM.nextInt(chars.length())));
        }

        return password.toString();
    }
}
