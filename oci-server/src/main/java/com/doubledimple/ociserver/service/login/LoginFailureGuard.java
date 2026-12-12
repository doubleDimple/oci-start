package com.doubledimple.ociserver.service.login;

import com.doubledimple.ociserver.config.exception.IpBannedException;
import com.doubledimple.ociserver.config.exception.SecurityQuestionRequiredException;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.service.LoginAttemptService;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Executor;

import static com.doubledimple.ocicommon.utils.IpUtils.getClientIpAddress;

/**
 * Uses the existing ban system's client-IP resolution. No credentials enter
 * counters or notifications, and notification delivery cannot undo a ban.
 */
@Service
@Slf4j
public class LoginFailureGuard {
    @Resource
    private LoginAttemptService loginAttemptService;

    @Resource
    private MessageFactory messageFactory;

    @Resource(name = "loginNotificationExecutor")
    private Executor notificationExecutor;

    public String assertAllowed(HttpServletRequest request) {
        String ip = getClientIpAddress(request);
        loginAttemptService.assertAllowed(ip);
        return ip;
    }

    public String assertLoginAllowed(HttpServletRequest request) {
        String ip = getClientIpAddress(request);
        loginAttemptService.assertLoginAllowed(ip);
        return ip;
    }

    public void assertNotSecurityQuestionLocked(String ip) {
        if (ip != null) {
            loginAttemptService.assertLoginAllowed(ip);
        }
    }

    public LoginAttemptService.SecurityQuestionStatus securityQuestionStatus(HttpServletRequest request) {
        String ip = getClientIpAddress(request);
        return loginAttemptService.getSecurityQuestionStatus(ip);
    }

    public void loginSucceeded(String ip) {
        loginAttemptService.loginSucceeded(ip);
    }

    public void withLoginLock(String ip, Runnable operation) {
        loginAttemptService.withLoginLock(ip, operation);
    }

    public void loginSucceededInCurrentTransaction(String ip) {
        loginAttemptService.loginSucceededInCurrentTransaction(ip);
    }

    public void failed(String ip, String username, boolean unknownUsername) {
        String failureReason = unknownUsername ? "用户名不存在" : "密码错误";
        LoginAttemptService.FailureKind kind = unknownUsername
                ? LoginAttemptService.FailureKind.UNKNOWN_USERNAME
                : LoginAttemptService.FailureKind.WRONG_PASSWORD;
        recordAndNotify(ip, "用户名", username, failureReason, kind, null);
    }

    public void tenancyFailed(String ip, String tenancyName) {
        String displayTenancy = (tenancyName == null || tenancyName.trim().isEmpty()) ? "(空)" : tenancyName.trim();
        recordAndNotify(ip, "输入租户名", displayTenancy, "租户名称错误",
                LoginAttemptService.FailureKind.TENANCY, "租户名称错误累计达到{threshold}次，自动封禁来源IP");
    }

    public void tenancyGateBlocked(String ip, String endpoint) {
        String displayEndpoint = (endpoint == null || endpoint.trim().isEmpty()) ? "(未知接口)" : endpoint.trim();
        recordAndNotify(ip, "请求接口", displayEndpoint, "未通过租户验证",
                LoginAttemptService.FailureKind.TENANCY, "未通过租户验证累计达到{threshold}次，自动封禁来源IP");
    }

    public LoginAttemptService.SecurityQuestionVerifyResult verifySecurityQuestion(String ip, String answer) {
        LoginAttemptService.SecurityQuestionVerifyResult result = loginAttemptService.verifySecurityQuestion(ip, answer);
        if (!result.isUnlocked()) {
            if (!result.isBanned() || result.isNewlyBanned()) {
                notifySecurityQuestionFailure(ip, result);
            }
            if (result.isBanned()) {
                throw new IpBannedException("自定义安全问题验证失败次数已达上限，IP 已被封禁，请联系管理员解封。");
            }
        }
        return result;
    }

    private void recordAndNotify(String ip, String targetLabel, String targetValue,
                                 String failureReason, LoginAttemptService.FailureKind kind,
                                 String customBanReason) {
        // This call commits independently before a credential exception is returned.
        LoginAttemptService.FailureResult result = loginAttemptService.recordFailure(ip, kind, customBanReason);
        if ((!result.isBanned() || result.isNewlyBanned())
                && (!result.isSecurityQuestionRequired() || result.isNewlySecurityQuestionLocked())) {
            notifyFailure(ip, targetLabel, targetValue, failureReason, result);
        }
        if (result.isBanned()) {
            throw new IpBannedException("登录失败次数已达上限，IP 已被封禁，请联系管理员解封。");
        }
        if (result.isSecurityQuestionRequired()) {
            throw new SecurityQuestionRequiredException(
                    "登录验证失败次数已达上限，请先回答自定义安全问题以解除锁定",
                    result.getSecurityQuestion(),
                    result.getSecurityQuestionRemainingAttempts(),
                    result.getSecurityQuestionMaxAttempts()
            );
        }
    }

    private void notifyFailure(String ip, String targetLabel, String targetValue,
                               String failureReason, LoginAttemptService.FailureResult result) {
        String outcome;
        if (result.isNewlyBanned()) {
            outcome = "处理结果：已自动封禁该 IP，需手动解封。\n";
        } else if (result.isNewlySecurityQuestionLocked()) {
            outcome = "处理结果：已触发自定义安全问题验证锁定，回答正确后方可继续登录。\n";
        } else {
            outcome = "处理结果：已记录失败，达到 " + result.getThreshold() + " 次后自动锁定或封禁。\n";
        }
        String message = "———— 异常登录警告 ————\n"
                + "来源 IP：" + safeText(ip, 64) + "\n"
                + targetLabel + "：" + safeText(targetValue, 128) + "\n"
                + "原因：" + failureReason + "\n"
                + "本次计数：" + result.getFailureCount() + "/" + result.getThreshold() + "\n"
                + "时间：" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n"
                + outcome
                + (result.isNewlyBanned() ? "解封命令：<code>/unbanIp " + safeText(ip, 64) + "</code>\n" : "")
                + "#安全告警";
        sendAlertAsync(message);
    }

    private void notifySecurityQuestionFailure(String ip, LoginAttemptService.SecurityQuestionVerifyResult result) {
        String outcome = result.isNewlyBanned()
                ? "处理结果：安全问题连续答错，已自动封禁该 IP，需手动解封。\n"
                : "处理结果：已记录失败，达到 " + result.getThreshold() + " 次后自动封禁。\n";
        String message = "———— 异常登录警告 ————\n"
                + "来源 IP：" + safeText(ip, 64) + "\n"
                + "验证环节：自定义安全问题\n"
                + "原因：安全问题答案错误\n"
                + "本次计数：" + result.getFailureCount() + "/" + result.getThreshold() + "\n"
                + "时间：" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n"
                + outcome
                + (result.isNewlyBanned() ? "解封命令：<code>/unbanIp " + safeText(ip, 64) + "</code>\n" : "")
                + "#安全告警";
        sendAlertAsync(message);
    }

    private void sendAlertAsync(String message) {
        try {
            notificationExecutor.execute(() -> {
                try {
                    messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplateText(message);
                } catch (Exception e) {
                    log.warn("登录失败通知发送失败，异常类型：{}", e.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException e) {
            log.warn("登录失败通知提交失败，异常类型：{}", e.getClass().getSimpleName());
        }
    }

    private static String safeText(String value, int maxLength) {
        if (value == null) return "";
        String truncated = value.substring(0, Math.min(value.length(), maxLength));
        return HtmlUtils.htmlEscape(truncated.replaceAll("[\\p{Cntrl}]", " "));
    }
}
