package com.doubledimple.ociserver.service.oracle.sync;

import com.doubledimple.dao.entity.Tenant;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 租户同步使用独立的有界队列，按需启动消费者，避免长期占用通用线程。
 */
@Component
@Slf4j
public class OciSyncQueueManager {

    @Resource
    OciSyncService ociSyncService;

    private final ThreadPoolExecutor syncExecutor = new ThreadPoolExecutor(
            5, 5, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(500),
            new ThreadFactoryBuilder().setNameFormat("oci-sync-%d").setDaemon(true).build(),
            new ThreadPoolExecutor.AbortPolicy());

    public OciSyncQueueManager() {
        syncExecutor.allowCoreThreadTimeOut(true);
    }

    /**
     * 将租户同步任务提交到队列
     */
    public boolean submitSyncTask(Tenant tenant) {
        Runnable task = () -> {
            try {
                processTenantSync(tenant);
            } catch (Exception e) {
                log.error("租户[{}]同步任务发生错误", tenant.getId(), e);
            }
        };
        try {
            syncExecutor.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            if (syncExecutor.isShutdown()) {
                return false;
            }
            // 队列满时保留原有的两秒等待。等待期间若已停机，撤回尚未开始的任务。
            try {
                if (syncExecutor.getQueue().offer(task, 2, TimeUnit.SECONDS)) {
                    return !syncExecutor.isShutdown() || !syncExecutor.remove(task);
                }
                log.warn("队列已满，无法添加租户[{}]同步任务", tenant.getId());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /**
     * 批量提交租户同步任务到队列
     */
    public int submitAllTenants(Iterable<Tenant> tenants) {
        int count = 0;
        for (Tenant tenant : tenants) {
            if (submitSyncTask(tenant)) {
                count++;
            }
        }
        log.info("已将{}个租户同步任务提交到队列", count);
        return count;
    }

    /**
     * 获取当前队列深度
     */
    public int getQueueDepth() {
        return syncExecutor.getQueue().size();
    }

    @PreDestroy
    public void shutdown() {
        log.debug("关闭OCI同步队列管理器...");
        syncExecutor.shutdown();
        try {
            if (!syncExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                syncExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            syncExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.debug("OCI同步队列管理器已关闭");
    }

    public void processTenantSync(Tenant tenant) {
        ociSyncService.processTenantSync(tenant);
    }

}
