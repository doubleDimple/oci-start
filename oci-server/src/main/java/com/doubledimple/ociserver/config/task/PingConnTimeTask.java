package com.doubledimple.ociserver.config.task;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ocicommon.utils.PingUtil;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_VPS_OFFLINE_TEMPLATE;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_VPS_ONLINE_TEMPLATE;

/** 实例公网 IP 连通性检测。 */
@Service
@Slf4j
public class PingConnTimeTask {

    @Resource
    private TenantRepository tenantRepository;

    @Resource
    private MessageFactory messageFactory;

    @Resource
    private OracleInstanceDetailRepository oracleInstanceDetailRepository;

    @Resource(name = "pingExecutor")
    private ExecutorService pingExecutor;

    @Resource(name = "eventExecutor")
    private Executor eventExecutor;

    // 每批独立计时，避免大量实例填满队列或末尾实例一直得不到检测。
    private static final int BATCH_TIMEOUT_MINUTES = 4;
    private static final int BATCH_SIZE = 64;

    @Transactional
    public void pingConnTime() {
        doBatchPing(oracleInstanceDetailRepository.findByEnablePingAndCloudType(1, 1));
    }

    @Transactional
    public boolean batchPing() {
        return doBatchPing(oracleInstanceDetailRepository.findByCloudType(1));
    }

    private boolean doBatchPing(List<InstanceDetails> instances) {
        if (CollectionUtils.isEmpty(instances)) {
            return true;
        }

        List<InstanceDetails> updatedList = new ArrayList<>();
        for (int start = 0; start < instances.size(); start += BATCH_SIZE) {
            List<InstanceDetails> batch = instances.subList(start, Math.min(start + BATCH_SIZE, instances.size()));
            List<Callable<Boolean>> checks = new ArrayList<>(batch.size());
            for (InstanceDetails instance : batch) {
                String ip = instance.getPublicIps();
                checks.add(() -> PingUtil.isReachable(ip));
            }

            try {
                // invokeAll 超时会取消未完成任务。只在事务线程内修改实体，迟到结果不能覆盖状态或发出通知。
                List<Future<Boolean>> results = pingExecutor.invokeAll(checks, BATCH_TIMEOUT_MINUTES, TimeUnit.MINUTES);
                boolean timedOut = false;
                for (int i = 0; i < results.size(); i++) {
                    Future<Boolean> result = results.get(i);
                    if (result.isCancelled()) {
                        timedOut = true;
                        continue;
                    }
                    InstanceDetails instance = batch.get(i);
                    try {
                        int notifyType = instance.check(result.get());
                        updatedList.add(instance);
                        if (instance.shouldSendNotification(notifyType)) {
                            enqueueNotification(instance, notifyType);
                        }
                    } catch (ExecutionException | RuntimeException e) {
                        log.error("实例 [{}] Ping 检测异常", instance.getDisplayName(), e);
                    }
                }
                if (timedOut) {
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("本轮 Ping 检测被中断");
                break;
            } catch (RejectedExecutionException e) {
                log.warn("Ping 线程池忙或已关闭，停止提交本轮剩余任务");
                break;
            }
        }

        if (!updatedList.isEmpty()) {
            oracleInstanceDetailRepository.saveAll(updatedList);
        }
        if (updatedList.size() < instances.size()) {
            log.warn("本轮 Ping 检测超时或未完成，已更新 {} / {} 个实例", updatedList.size(), instances.size());
            return false;
        }
        return true;
    }

    private void enqueueNotification(InstanceDetails instance, int notifyType) {
        Tenant tenant = tenantRepository.findById(instance.getTenantId()).orElse(null);
        if (tenant == null) {
            return;
        }
        String region = RegionEnum.getRegionCode(tenant.getRegion());
        String message = notifyType == 1
                ? String.format(MESSAGE_VPS_ONLINE_TEMPLATE, tenant.getUserName(), region,
                        instance.getPublicIps(), instance.getDisplayName())
                : String.format(MESSAGE_VPS_OFFLINE_TEMPLATE, tenant.getUserName(), region,
                        instance.getPublicIps(), instance.getDisplayName(), java.time.LocalDateTime.now()
                                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));

        // 只传不可变的通知文本，避免异步访问事务实体或让慢通知占用 Ping 工作线程。
        eventExecutor.execute(() -> {
            try {
                messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(message);
            } catch (RuntimeException e) {
                log.warn("Ping 状态通知发送异常，异常类型: {}", e.getClass().getSimpleName());
            }
        });
        instance.markNotificationSent(notifyType);
    }
}
