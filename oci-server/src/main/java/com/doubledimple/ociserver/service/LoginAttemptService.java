package com.doubledimple.ociserver.service;

import com.doubledimple.dao.entity.BanRecord;
import com.doubledimple.dao.entity.LoginFailureState;
import com.doubledimple.dao.repository.BanRecordRepository;
import com.doubledimple.dao.repository.LoginFailureStateRepository;
import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException;
import com.doubledimple.ociserver.pojo.request.LoginSecurityConfig;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import com.doubledimple.ociserver.service.security.LoginIpTransactions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 持久化登录失败计数。各失败类别独立累加，支持可配置阈值与自定义安全问题二次解锁。
 * 只有完整登录成功、答对自定义安全问题或人工解封才清零。
 */
@Service
public class LoginAttemptService {

    public enum FailureKind {
        TENANCY,
        UNKNOWN_USERNAME,
        WRONG_PASSWORD
    }

    private final LoginFailureStateRepository failureRepository;
    private final BanRecordRepository banRepository;
    private final LoginIpTransactions transactions;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    public LoginAttemptService(LoginFailureStateRepository failureRepository,
                               BanRecordRepository banRepository,
                               LoginIpTransactions transactions) {
        this.failureRepository = failureRepository;
        this.banRepository = banRepository;
        this.transactions = transactions;
    }

    public void assertAllowed(String ip) {
        transactions.execute(ip, address -> {
            assertNotBanned(address);
            return null;
        });
    }

    public void assertLoginAllowed(String ip) {
        transactions.execute(ip, address -> {
            assertNotBanned(address);
            assertNotSecurityQuestionLockedInternal(address);
            return null;
        });
    }

    public SecurityQuestionStatus getSecurityQuestionStatus(String ip) {
        return transactions.execute(ip, address -> {
            if (findActiveBan(address) != null) {
                return new SecurityQuestionStatus(true, false, "", 0, 0);
            }
            LoginFailureState state = failureRepository.findById(address).orElse(null);
            if (state == null || !state.isSecurityQuestionLocked()) {
                return new SecurityQuestionStatus(false, false, "", 0, 0);
            }
            LoginSecurityConfig policy = currentPolicy();
            if (!policy.isSecurityQuestionActive()) {
                state.setSecurityQuestionLocked(false);
                state.setSecurityQuestionFailureCount(0);
                failureRepository.save(state);
                return new SecurityQuestionStatus(false, false, "", 0, 0);
            }
            int maxAttempts = policy.getSecurityQuestionMaxFailures();
            int remaining = Math.max(0, maxAttempts - state.getSecurityQuestionFailureCount());
            return new SecurityQuestionStatus(false, true, policy.getSecurityQuestion(), remaining, maxAttempts);
        });
    }

    /**
     * 返回前计数与封禁已在同一个独立事务中提交；提交失败时抛出异常，不返回成功结果。
     */
    public FailureResult recordFailure(String ip, boolean unknownUsername) {
        return recordFailure(ip, unknownUsername ? FailureKind.UNKNOWN_USERNAME : FailureKind.WRONG_PASSWORD, null);
    }

    /**
     * 返回前计数与封禁已在同一个独立事务中提交；提交失败时抛出异常，不返回成功结果。
     * 支持为特定登录门禁场景指定封禁原因。
     */
    public FailureResult recordFailure(String ip, boolean unknownUsername, String customBanReason) {
        return recordFailure(ip, unknownUsername ? FailureKind.UNKNOWN_USERNAME : FailureKind.WRONG_PASSWORD, customBanReason);
    }

    /**
     * 按失败类型记录失败计数；达到配置阈值时，若已配置自定义安全问题则先进入安全问题锁定态，否则直接封禁来源 IP。
     */
    public FailureResult recordFailure(String ip, FailureKind kind, String customBanReason) {
        return transactions.execute(ip, address -> {
            LoginSecurityConfig policy = currentPolicy();
            int threshold = thresholdFor(kind, policy);
            boolean unknownUsername = kind != FailureKind.WRONG_PASSWORD;
            LoginFailureState state = failureRepository.findById(address).orElse(null);
            int previousCount = state == null ? 0 : countFor(state, kind);

            if (findActiveBan(address) != null) {
                return new FailureResult(previousCount, threshold, unknownUsername, false, true, false, false, "", 0);
            }
            if (state != null && state.isSecurityQuestionLocked()) {
                if (policy.isSecurityQuestionActive()) {
                    int maxQ = policy.getSecurityQuestionMaxFailures();
                    int remainingQ = Math.max(0, maxQ - state.getSecurityQuestionFailureCount());
                    return new FailureResult(previousCount, threshold, unknownUsername, false, false,
                            true, false, policy.getSecurityQuestion(), remainingQ, maxQ);
                }
                state.setSecurityQuestionLocked(false);
                state.setSecurityQuestionFailureCount(0);
            }
            if (state == null) {
                state = new LoginFailureState();
                state.setIpAddress(address);
            }

            int failureCount = Math.min(previousCount + 1, threshold);
            setCountFor(state, kind, failureCount);
            state.setLastFailureTime(LocalDateTime.now());

            boolean limitReached = failureCount >= threshold;
            if (limitReached && policy.isSecurityQuestionActive()) {
                state.setSecurityQuestionLocked(true);
                state.setSecurityQuestionFailureCount(0);
                failureRepository.save(state);
                int maxQ = policy.getSecurityQuestionMaxFailures();
                return new FailureResult(failureCount, threshold, unknownUsername, false, false,
                        true, true, policy.getSecurityQuestion(), maxQ, maxQ);
            }

            failureRepository.save(state);

            if (limitReached) {
                saveBanRecord(address, resolveBanReason(kind, threshold, customBanReason));
                return new FailureResult(failureCount, threshold, unknownUsername, true, true, false, false, "", 0);
            }
            return new FailureResult(failureCount, threshold, unknownUsername, false, false, false, false, "", 0);
        });
    }

    /**
     * 校验自定义安全问题答案。回答正确则解除该 IP 的安全问题锁定并清零失败计数；
     * 回答错误累计达到上限后自动升级为 IP 封禁。
     */
    public SecurityQuestionVerifyResult verifySecurityQuestion(String ip, String rawAnswer) {
        return transactions.execute(ip, address -> {
            assertNotBanned(address);
            LoginFailureState state = failureRepository.findById(address).orElse(null);
            if (state == null || !state.isSecurityQuestionLocked()) {
                return SecurityQuestionVerifyResult.unlocked();
            }
            LoginSecurityConfig policy = currentPolicy();
            if (!policy.isSecurityQuestionActive()) {
                clearFailures(address);
                return SecurityQuestionVerifyResult.unlocked();
            }
            boolean matched = systemConfigService != null && systemConfigService.verifySecurityQuestionAnswer(rawAnswer);
            if (matched) {
                clearFailures(address);
                return SecurityQuestionVerifyResult.unlocked();
            }
            int threshold = policy.getSecurityQuestionMaxFailures();
            int nextCount = Math.min(state.getSecurityQuestionFailureCount() + 1, threshold);
            state.setSecurityQuestionFailureCount(nextCount);
            state.setLastFailureTime(LocalDateTime.now());
            boolean newlyBanned = nextCount >= threshold;
            if (newlyBanned) {
                state.setSecurityQuestionLocked(false);
                failureRepository.save(state);
                saveBanRecord(address, "自定义安全问题验证失败累计达到" + threshold + "次，自动封禁来源IP");
                return SecurityQuestionVerifyResult.failed(nextCount, threshold, true, true);
            }
            failureRepository.save(state);
            return SecurityQuestionVerifyResult.failed(nextCount, threshold, false, false);
        });
    }

    /**
     * 必须在所有登录步骤（包括二次验证）完成后调用。
     * 已被并发请求封禁或安全问题锁定时拒绝登录，不能用正确密码清除封禁。
     */
    public void loginSucceeded(String ip) {
        transactions.execute(ip, address -> {
            assertNotBanned(address);
            assertNotSecurityQuestionLockedInternal(address);
            clearFailures(address);
            return null;
        });
    }

    public void withLoginLock(String ip, Runnable operation) {
        transactions.withLock(ip, address -> {
            operation.run();
            return null;
        });
    }

    /** The caller holds the IP monitor around the entire global-login transaction and its commit. */
    public void loginSucceededInCurrentTransaction(String ip) {
        transactions.executeInCurrentTransaction(ip, address -> {
            assertNotBanned(address);
            assertNotSecurityQuestionLockedInternal(address);
            clearFailures(address);
            return null;
        });
    }

    public void reset(String ip) {
        transactions.execute(ip, address -> {
            clearFailures(address);
            return null;
        });
    }

    private LoginSecurityConfig currentPolicy() {
        return systemConfigService != null ? systemConfigService.getLoginSecurityConfig() : new LoginSecurityConfig();
    }

    private int thresholdFor(FailureKind kind, LoginSecurityConfig policy) {
        switch (kind) {
            case TENANCY:
                return policy.getTenancyMaxFailures();
            case UNKNOWN_USERNAME:
                if (systemConfigService != null && systemConfigService.isCredentialMaxFailuresConfigured()) {
                    return policy.getCredentialMaxFailures();
                }
                return LoginSecurityConfig.DEFAULT_UNKNOWN_USERNAME_MAX_FAILURES;
            case WRONG_PASSWORD:
            default:
                return policy.getCredentialMaxFailures();
        }
    }

    private static int countFor(LoginFailureState state, FailureKind kind) {
        switch (kind) {
            case TENANCY:
                return state.getTenancyFailureCount();
            case UNKNOWN_USERNAME:
                return state.getUnknownUsernameCount();
            case WRONG_PASSWORD:
            default:
                return state.getWrongPasswordCount();
        }
    }

    private static void setCountFor(LoginFailureState state, FailureKind kind, int value) {
        switch (kind) {
            case TENANCY:
                state.setTenancyFailureCount(value);
                break;
            case UNKNOWN_USERNAME:
                state.setUnknownUsernameCount(value);
                break;
            case WRONG_PASSWORD:
            default:
                state.setWrongPasswordCount(value);
                break;
        }
    }

    private static String resolveBanReason(FailureKind kind, int threshold, String customBanReason) {
        if (customBanReason != null && !customBanReason.trim().isEmpty()) {
            return customBanReason.replace("{threshold}", String.valueOf(threshold));
        }
        switch (kind) {
            case TENANCY:
                return "租户验证失败累计达到" + threshold + "次，自动封禁来源IP";
            case UNKNOWN_USERNAME:
                return "用户名错误累计达到" + threshold + "次，自动封禁来源IP";
            case WRONG_PASSWORD:
            default:
                return "密码错误累计达到" + threshold + "次，自动封禁来源IP";
        }
    }

    private void saveBanRecord(String address, String reason) {
        // 每次重新封禁保留独立记录，已解封记录不可覆盖。
        BanRecord ban = new BanRecord();
        ban.setIpAddress(address);
        ban.setStatus(1);
        ban.setSource("登录失败自动封禁");
        ban.setOperatorName("system");
        ban.setReason(reason);
        ban.setCreateTime(LocalDateTime.now());
        ban.setUnbanTime(null);
        banRepository.save(ban);
    }

    private void clearFailures(String ip) {
        failureRepository.findById(ip).ifPresent(failureRepository::delete);
    }

    private BanRecord findActiveBan(String ip) {
        return banRepository.findTopByIpAddressAndStatusOrderByIdDesc(ip, 1);
    }

    private void assertNotBanned(String ip) {
        if (findActiveBan(ip) != null) {
            throw new IpBannedException("您的IP已被封禁");
        }
    }

    private void assertNotSecurityQuestionLockedInternal(String ip) {
        LoginFailureState state = failureRepository.findById(ip).orElse(null);
        if (state == null || !state.isSecurityQuestionLocked()) {
            return;
        }
        LoginSecurityConfig policy = currentPolicy();
        if (!policy.isSecurityQuestionActive()) {
            state.setSecurityQuestionLocked(false);
            state.setSecurityQuestionFailureCount(0);
            failureRepository.save(state);
            return;
        }
        int maxAttempts = policy.getSecurityQuestionMaxFailures();
        int remaining = Math.max(0, maxAttempts - state.getSecurityQuestionFailureCount());
        throw new SecurityQuestionRequiredException(
                "登录验证失败次数已达上限，请先回答自定义安全问题以解除锁定",
                policy.getSecurityQuestion(),
                remaining,
                maxAttempts
        );
    }

    public static final class SecurityQuestionStatus {
        private final boolean ipBanned;
        private final boolean required;
        private final String question;
        private final int remainingAttempts;
        private final int maxAttempts;

        public SecurityQuestionStatus(boolean ipBanned, boolean required, String question,
                                      int remainingAttempts, int maxAttempts) {
            this.ipBanned = ipBanned;
            this.required = required;
            this.question = question == null ? "" : question;
            this.remainingAttempts = Math.max(0, remainingAttempts);
            this.maxAttempts = Math.max(0, maxAttempts);
        }

        public boolean isIpBanned() {
            return ipBanned;
        }

        public boolean isRequired() {
            return required;
        }

        public String getQuestion() {
            return question;
        }

        public int getRemainingAttempts() {
            return remainingAttempts;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }
    }

    public static final class SecurityQuestionVerifyResult {
        private final boolean unlocked;
        private final int failureCount;
        private final int threshold;
        private final boolean newlyBanned;
        private final boolean banned;

        private SecurityQuestionVerifyResult(boolean unlocked, int failureCount, int threshold,
                                             boolean newlyBanned, boolean banned) {
            this.unlocked = unlocked;
            this.failureCount = failureCount;
            this.threshold = threshold;
            this.newlyBanned = newlyBanned;
            this.banned = banned;
        }

        public static SecurityQuestionVerifyResult unlocked() {
            return new SecurityQuestionVerifyResult(true, 0, 0, false, false);
        }

        public static SecurityQuestionVerifyResult failed(int failureCount, int threshold,
                                                          boolean newlyBanned, boolean banned) {
            return new SecurityQuestionVerifyResult(false, failureCount, threshold, newlyBanned, banned);
        }

        public boolean isUnlocked() {
            return unlocked;
        }

        public int getFailureCount() {
            return failureCount;
        }

        public int getThreshold() {
            return threshold;
        }

        public int getRemainingAttempts() {
            return Math.max(0, threshold - failureCount);
        }

        public boolean isNewlyBanned() {
            return newlyBanned;
        }

        public boolean isBanned() {
            return banned;
        }
    }

    public static final class FailureResult {
        private final int failureCount;
        private final int threshold;
        private final boolean unknownUsername;
        private final boolean newlyBanned;
        private final boolean banned;
        private final boolean securityQuestionRequired;
        private final boolean newlySecurityQuestionLocked;
        private final String securityQuestion;
        private final int securityQuestionRemainingAttempts;
        private final int securityQuestionMaxAttempts;

        private FailureResult(int failureCount, int threshold, boolean unknownUsername,
                              boolean newlyBanned, boolean banned,
                              boolean securityQuestionRequired, boolean newlySecurityQuestionLocked,
                              String securityQuestion, int securityQuestionMaxAttempts) {
            this(failureCount, threshold, unknownUsername, newlyBanned, banned,
                    securityQuestionRequired, newlySecurityQuestionLocked,
                    securityQuestion, securityQuestionMaxAttempts, securityQuestionMaxAttempts);
        }

        private FailureResult(int failureCount, int threshold, boolean unknownUsername,
                              boolean newlyBanned, boolean banned,
                              boolean securityQuestionRequired, boolean newlySecurityQuestionLocked,
                              String securityQuestion, int securityQuestionRemainingAttempts,
                              int securityQuestionMaxAttempts) {
            this.failureCount = failureCount;
            this.threshold = threshold;
            this.unknownUsername = unknownUsername;
            this.newlyBanned = newlyBanned;
            this.banned = banned;
            this.securityQuestionRequired = securityQuestionRequired;
            this.newlySecurityQuestionLocked = newlySecurityQuestionLocked;
            this.securityQuestion = securityQuestion == null ? "" : securityQuestion;
            this.securityQuestionRemainingAttempts = Math.max(0, securityQuestionRemainingAttempts);
            this.securityQuestionMaxAttempts = Math.max(0, securityQuestionMaxAttempts);
        }

        public int getFailureCount() {
            return failureCount;
        }

        public int getThreshold() {
            return threshold;
        }

        public boolean isUnknownUsername() {
            return unknownUsername;
        }

        public boolean isNewlyBanned() {
            return newlyBanned;
        }

        public boolean isBanned() {
            return banned;
        }

        public boolean isSecurityQuestionRequired() {
            return securityQuestionRequired;
        }

        public boolean isNewlySecurityQuestionLocked() {
            return newlySecurityQuestionLocked;
        }

        public String getSecurityQuestion() {
            return securityQuestion;
        }

        public int getSecurityQuestionRemainingAttempts() {
            return securityQuestionRemainingAttempts;
        }

        public int getSecurityQuestionMaxAttempts() {
            return securityQuestionMaxAttempts;
        }
    }
}
