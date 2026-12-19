package com.doubledimple.ociserver.config.datamigration.cloud;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Hourly lightweight scheduler for automatic encrypted object storage backups.
 * Evaluates each enabled profile's scheduleHour / scheduleDayOfWeek and avoids duplicate runs in the same hour.
 */
@Slf4j
@Component
public class CloudBackupScheduler {
    private final CloudBackupService cloudBackupService;

    public CloudBackupScheduler(CloudBackupService cloudBackupService) {
        this.cloudBackupService = cloudBackupService;
    }

    @Scheduled(cron = "0 5 * * * ?")
    public void runScheduledBackups() {
        List<CloudBackupModels.StorageProfile> enabled = cloudBackupService.snapshotEnabledAutoProfiles();
        if (enabled.isEmpty()) return;
        ZonedDateTime now = ZonedDateTime.now(ZoneId.systemDefault());
        for (CloudBackupModels.StorageProfile profile : enabled) {
            if (!shouldRunNow(profile, now)) continue;
            try {
                cloudBackupService.uploadBackupNow(profile.getId(), null);
            } catch (Exception e) {
                log.warn("定时云端备份执行失败: profile={}, error={}", profile.getName(), e.getMessage());
            }
        }
    }

    static boolean shouldRunNow(CloudBackupModels.StorageProfile profile, ZonedDateTime now) {
        if (!profile.isAutoBackupEnabled()) return false;
        if (now.getHour() != profile.getScheduleHour()) return false;
        if ("weekly".equalsIgnoreCase(profile.getScheduleType())
                && now.getDayOfWeek().getValue() != profile.getScheduleDayOfWeek()) {
            return false;
        }
        String lastAt = profile.getLastBackupAt();
        if (lastAt != null && !lastAt.trim().isEmpty()) {
            try {
                ZonedDateTime last = Instant.parse(lastAt.trim()).atZone(now.getZone());
                if (last.toLocalDate().equals(now.toLocalDate()) && last.getHour() == now.getHour()) {
                    return false;
                }
            } catch (Exception ignored) { /* Proceed if timestamp format is unexpected. */ }
        }
        return true;
    }
}
