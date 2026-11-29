package com.doubledimple.ociserver.controller;

/**
 * [TEMP_RESET_PWD] 应急本机（仅 127.0.0.1 / ::1 直连）一次性重置密码并解除全站 3 次登录封禁接口。
 *
 * <p>默认全部注释关闭（不注册 Spring Bean、不开放路由）。需要应急使用时，按
 * {@code tasks/local-password-reset-guide.md} 取消本类、{@code SaTokenConfig} 及
 * {@code GlobalLoginGuard#clearGlobalLock} 的注释后打包使用，用完立即重新注释。</p>
 */
/*
import cn.dev33.satoken.stp.StpUtil;
import com.doubledimple.dao.entity.BanRecord;
import com.doubledimple.dao.entity.LoginUser;
import com.doubledimple.dao.repository.BanRecordRepository;
import com.doubledimple.dao.repository.LoginFailureStateRepository;
import com.doubledimple.dao.repository.LoginUserRepository;
import com.doubledimple.ociserver.config.annotations.AuditLog;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import com.doubledimple.ociserver.service.login.GlobalLoginGuard;
import com.google.common.net.InetAddresses;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@RestController
@AuditLog(ignore = true)
public class TemporaryLocalPasswordResetController {

    @Autowired
    private LoginUserRepository loginUserRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private GlobalLoginGuard globalLoginGuard;

    @Autowired
    private BanRecordRepository banRecordRepository;

    @Autowired
    private LoginFailureStateRepository loginFailureStateRepository;

    private final AtomicBoolean consumed = new AtomicBoolean(false);

    @Data
    public static class LocalResetRequest {
        private String username;
        private String newPassword;
        private String unbanIp;
        private Boolean unbanAll;
    }

    @PostMapping("/api/temp/local-reset-password")
    public ResponseEntity<Map<String, Object>> resetPassword(
            @RequestBody(required = false) LocalResetRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");

        if (!isDirectLoopback(request)) {
            return error(403, "仅允许在服务器本机 127.0.0.1 直连调用");
        }

        if (consumed.get()) {
            return error(410, "本次运行周期的临时重置入口已使用并自动失效");
        }

        if (body == null || !isValidNewPassword(body.getNewPassword())) {
            return error(400, "请提供合法的 newPassword（长度 8-128 位，不含首尾空格或控制字符）");
        }

        synchronized (this) {
            if (consumed.get()) {
                return error(410, "本次运行周期的临时重置入口已使用并自动失效");
            }

            LoginUser targetUser;
            String requestedUsername = body.getUsername() == null ? "" : body.getUsername().trim();
            if (!requestedUsername.isEmpty()) {
                Optional<LoginUser> found = loginUserRepository.findByUsername(requestedUsername);
                if (!found.isPresent()) {
                    return error(404, "未找到用户: " + requestedUsername);
                }
                targetUser = found.get();
            } else {
                List<LoginUser> allUsers = loginUserRepository.findAll();
                if (allUsers.isEmpty()) {
                    return error(404, "系统中尚未创建登录账号");
                }
                if (allUsers.size() > 1) {
                    List<String> names = allUsers.stream().map(LoginUser::getUsername).collect(Collectors.toList());
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("success", false);
                    err.put("message", "存在多个账号，请显式传入 username");
                    err.put("usernames", names);
                    return ResponseEntity.status(400).header("Cache-Control", "no-store").body(err);
                }
                targetUser = allUsers.get(0);
            }

            targetUser.setPassword(passwordEncoder.encode(body.getNewPassword()));
            loginUserRepository.save(targetUser);

            globalLoginGuard.clearGlobalLock();

            try {
                StpUtil.logout(targetUser.getUsername());
            } catch (Exception ignored) {
            }

            int unbannedCount = 0;
            String unbannedIp = null;
            if (Boolean.TRUE.equals(body.getUnbanAll())) {
                unbannedCount = unbanAllIps();
            } else if (body.getUnbanIp() != null && !body.getUnbanIp().trim().isEmpty()) {
                InetAddress parsed = IpWhitelistService.parseIpLiteral(body.getUnbanIp().trim());
                if (parsed == null) {
                    return error(400, "unbanIp 格式无效");
                }
                unbannedIp = InetAddresses.toAddrString(parsed);
                unbannedCount = unbanIp(unbannedIp);
            }

            consumed.set(true);
            log.warn("[TEMP_RESET_PWD] 已通过服务器本机临时接口重置用户 [{}] 密码并解除全站 3 次登录锁，入口已自动失效。",
                    targetUser.getUsername());

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("success", true);
            ok.put("username", targetUser.getUsername());
            ok.put("globalLockCleared", true);
            if (Boolean.TRUE.equals(body.getUnbanAll())) {
                ok.put("unbannedAllRecords", unbannedCount);
            } else if (unbannedIp != null) {
                ok.put("unbannedIp", unbannedIp);
                ok.put("unbannedRecords", unbannedCount);
            }
            ok.put("message", "密码已重置且全站 3 次登录封禁已解除，请使用返回的 username 与新密码登录，并尽快重新注释临时接口。");
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(ok);
        }
    }

    private static boolean isDirectLoopback(HttpServletRequest request) {
        if (request == null) return false;
        if (request.getHeader("X-Forwarded-For") != null
                || request.getHeader("Forwarded") != null
                || request.getHeader("X-Real-IP") != null) {
            return false;
        }
        return IpWhitelistService.isLoopbackIp(request.getRemoteAddr());
    }

    private int unbanIp(String ip) {
        int count = 0;
        if (banRecordRepository != null) {
            List<BanRecord> active = banRecordRepository.findAllByIpAddressAndStatusOrderByIdDesc(ip, 1);
            if (active != null && !active.isEmpty()) {
                LocalDateTime now = LocalDateTime.now();
                for (BanRecord rec : active) {
                    rec.setStatus(0);
                    rec.setUnbanTime(now);
                    rec.setUnbanReason("服务器本机临时重置密码顺带解封");
                    rec.setUnbanOperatorName("local-temp-reset");
                    banRecordRepository.save(rec);
                    count++;
                }
            }
        }
        if (loginFailureStateRepository != null) {
            try {
                if (loginFailureStateRepository.existsById(ip)) {
                    loginFailureStateRepository.deleteById(ip);
                }
            } catch (Exception ignored) {
            }
        }
        return count;
    }

    private int unbanAllIps() {
        int count = 0;
        if (banRecordRepository != null) {
            LocalDateTime now = LocalDateTime.now();
            for (BanRecord rec : banRecordRepository.findAll()) {
                if (Integer.valueOf(1).equals(rec.getStatus())) {
                    rec.setStatus(0);
                    rec.setUnbanTime(now);
                    rec.setUnbanReason("服务器本机临时重置密码顺带解封");
                    rec.setUnbanOperatorName("local-temp-reset");
                    banRecordRepository.save(rec);
                    count++;
                }
            }
        }
        if (loginFailureStateRepository != null) {
            try {
                loginFailureStateRepository.deleteAll();
            } catch (Exception ignored) {
            }
        }
        return count;
    }

    private static boolean isValidNewPassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) return false;
        if (Character.isWhitespace(password.charAt(0))
                || Character.isWhitespace(password.charAt(password.length() - 1))) return false;
        for (int i = 0; i < password.length(); i++) {
            if (Character.isISOControl(password.charAt(i))) return false;
        }
        return true;
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", false);
        map.put("message", message);
        return ResponseEntity.status(status).header("Cache-Control", "no-store").body(map);
    }
}
*/
