package com.doubledimple.ociserver.config.telegram;

import com.doubledimple.dao.entity.TelegramUser;
import com.doubledimple.dao.repository.TelegramUserRepository;
import com.doubledimple.ociserver.pojo.request.TelegramConfig;
import com.doubledimple.ociserver.service.impl.system.SystemConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import org.telegram.telegrambots.updatesreceivers.DefaultBotSession;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@Slf4j
public class TelegramUserService {

    @Resource
    private TelegramUserRepository telegramUserRepository;

    @Resource
    private TelegramBotConfig telegramBotConfig;

    @Lazy
    @Resource
    private SystemConfigService systemConfigService;

    /**
     * 严格校验发送者是否为后台已启用且绑定的唯一私聊管理员（userId == chatId == telegram.chat.id）。
     */
    public boolean isConfiguredOwner(Long userId, Long chatId) {
        if (userId == null || userId <= 0 || chatId == null || !userId.equals(chatId)) {
            return false;
        }
        if (systemConfigService == null) {
            return false;
        }
        TelegramConfig config = systemConfigService.getTelegramConfig();
        if (config == null || !config.isEnabled() || config.getChatId() == null) {
            return false;
        }
        String configuredChatId = config.getChatId().trim();
        if (!configuredChatId.matches("[1-9][0-9]{0,18}")) {
            return false;
        }
        try {
            return Long.parseLong(configuredChatId) == userId.longValue();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 检查用户是否有权限（必须同时满足：已激活授权 + 与当前后台配置的绑定 chatId 一致）
     */
    public boolean isUserAuthorized(Long userId) {
        return isConfiguredOwner(userId, userId)
                && telegramUserRepository.existsByUserIdAndIsAuthorized(userId, true);
    }

    public TelegramUser getUserById(Long userId) {
        return telegramUserRepository.findByUserId(userId).orElse(null);
    }

    public TelegramUser getUserById() {
        List<TelegramUser> all = telegramUserRepository.findAll();
        if (!CollectionUtils.isEmpty(all)) {
            return all.get(0);
        } else {
            return null;
        }
    }

    /**
     * 注册新用户（仅允许后台配置的绑定管理员注册，防止未激活窗口被外部用户抢注）
     */
    @Transactional
    public TelegramUser registerUser(TelegramUser telegramUser) {
        final Long userId = telegramUser != null ? telegramUser.getUserId() : null;
        if (!isConfiguredOwner(userId, userId)) {
            throw new SecurityException("未授权的 Telegram 账号，拒绝注册");
        }
        final String username = telegramUser.getUsername();
        final String firstName = telegramUser.getFirstName();
        final String lastName = telegramUser.getLastName();
        Optional<TelegramUser> existingUser = telegramUserRepository.findByUserId(userId);

        if (existingUser.isPresent()) {
            // 更新最后活跃时间
            TelegramUser user = existingUser.get();
            user.setLastActiveAt(LocalDateTime.now());
            user.setActive(telegramUser.getActive());
            return telegramUserRepository.save(user);
        } else {
            // 创建新用户
            TelegramUser newUser = new TelegramUser();
            newUser.setUserId(userId);
            newUser.setUsername(username);
            newUser.setFirstName(firstName);
            newUser.setLastName(lastName);
            newUser.setIsAuthorized(true);
            newUser.setActive(telegramUser.getActive());

            TelegramUser savedUser = telegramUserRepository.save(newUser);
            log.info("新用户注册成功: userId={}", userId);
            return savedUser;
        }
    }

    /**
     * 更新用户最后活跃时间
     */
    @Transactional
    public void updateUserLastActive(Long userId) {
        Optional<TelegramUser> user = telegramUserRepository.findByUserId(userId);
        if (user.isPresent()) {
            user.get().setLastActiveAt(LocalDateTime.now());
            telegramUserRepository.save(user.get());
        }
    }

    /**
     * 校验用户权限：默认拒绝；仅允许与后台配置 chatId 严格匹配的绑定私聊管理员。
     */
    public boolean checkUser(Long id) {
        return checkUser(id, id);
    }

    public boolean checkUser(Long userId, Long chatId) {
        if (!isConfiguredOwner(userId, chatId)) {
            return false;
        }
        TelegramUser firstUser = getUserById();
        if (firstUser != null) {
            return firstUser.getUserId().equals(userId);
        }
        return true;
    }

    @Transactional
    public void delCurrentBot() {
        telegramUserRepository.deleteAll();
        telegramBotConfig.stopBot();
    }

    @Transactional
    public void clearUsersForExplicitRestart() {
        telegramUserRepository.deleteAll();
    }

    public DefaultBotSession getSession() {
        return telegramBotConfig.getBotSession();
    }
}
