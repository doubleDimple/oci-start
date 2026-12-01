package com.doubledimple.ociserver.config.task;

import com.doubledimple.dao.entity.BootInstance;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.BootInstanceRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.BootTaskTypeEnum;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.OciLogBuilder;
import com.doubledimple.ociserver.pojo.domain.dto.OracleInstanceDetail;
import com.doubledimple.ociserver.pojo.domain.dto.User;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import com.doubledimple.ociserver.service.BootTotalInstanceService;
import com.doubledimple.ociserver.service.oracle.OciInstancePollingExecutor;
import com.doubledimple.ociserver.service.oracle.OracleCloudService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;

import static com.doubledimple.ociserver.config.constant.GenPojoUtils.bootPojo;

/**
 * @author doubleDimple
 * @date 2024:10:24日 22:36
 */
@Service
@Slf4j
public class StartBootInstanceTask {

    @Resource
    private TenantRepository tenantRepository;

    @Resource
    private BootInstanceRepository bootInstanceRepository;

    @Resource
    OracleCloudService oracleCloudService;

    @Resource
    private OciInstancePollingExecutor ociInstancePollingExecutor;

    @Resource
    private BootTotalInstanceService bootTotalInstanceService;

    @Resource
    MessageFactory messageFactory;

    @Resource
    @Lazy
    private OciLogBuilder ociLogBuilder;

    @Resource
    private ApplicationEventPublisher eventPublisher;


    /**
    * @Description: 手动开机逻辑,暂时这样处理吧
    * @Param: [com.doubledimple.ociserver.domain.BootInstance]
    * @return: void
    * @Author doubleDimple
    * @Date: 1/4/25 8:34 AM
    */
    public void doStartInstance(BootInstance bootInstance){
        BootTaskTypeEnum taskType = BootTaskTypeEnum.from(bootInstance.getTaskType());
        Tenant tenant = tenantRepository.findById(bootInstance.getTenantId()).orElse(null);
        if (tenant == null) {
            log.warn("手动触发任务失败，租户不存在 - TaskId: {}", bootInstance.getBootId());
            return;
        }

        if (!taskType.isCreate()) {
            doManualPollingAttempt(bootInstance, tenant, taskType);
            return;
        }

        User user = bootPojo(tenant, bootInstance);

        user.setIsRunning(true);
        user.setIsSuccess(false);

        if (log.isDebugEnabled()){
            log.info("");
            log.info("<============================================>");
            log.info("用户:[{}]开始枪机....", user.getUserName());
            log.info("<============================================>");
            log.info("");
        }


        try {
            oracleCloudService.createInstanceData(user);
        } catch (Exception e) {
            log.error("抢机任务执行失败，用户：{}，原因：{}", user.getUserName(), e.getMessage(), e);
        }
    }

    private void doManualPollingAttempt(BootInstance bootInstance, Tenant tenant, BootTaskTypeEnum taskType) {
        String instanceLabel = StringUtils.defaultIfBlank(bootInstance.getTargetInstanceName(), bootInstance.getTargetInstanceId());
        try {
            OciInstancePollingExecutor.PollingAttemptResult res = ociInstancePollingExecutor.executeAttempt(bootInstance, tenant);
            bootInstanceRepository.incrementAttemptCounters(bootInstance.getId());
            if (res.getStatus() == OciInstancePollingExecutor.AttemptStatus.SUCCEEDED) {
                bootInstanceRepository.markPollingTaskSuccess(bootInstance.getId());
                ociLogBuilder.buildOpenBootSuccess("[{}] 手动触发执行成功 - TaskId: {}, 实例: {}, 说明: {}",
                        taskType.getLabel(), bootInstance.getBootId(), instanceLabel, res.getMessage());
                try {
                    String msg = String.format("✅ [%s成功(手动触发)]\n账号: %s\n区域: %s\n实例: %s\n说明: %s",
                            taskType.getLabel(),
                            StringUtils.defaultIfBlank(tenant.getUserName(), tenant.getTenancyName()),
                            RegionEnum.getCodeByName(tenant.getRegion()),
                            instanceLabel,
                            res.getMessage());
                    messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(msg);
                } catch (Exception ignored) {
                    // ignore notification failure
                }
            } else if (res.getStatus() == OciInstancePollingExecutor.AttemptStatus.RETRY_LATER) {
                ociLogBuilder.buildOpenNoThrow("[{}] 手动触发暂未就绪 - TaskId: {}, 实例: {}, 原因: {}",
                        taskType.getLabel(), bootInstance.getBootId(), instanceLabel, res.getMessage());
            } else {
                bootInstanceRepository.updateBootInstanceStatusById(bootInstance.getId(), 0);
                bootInstanceRepository.incrementFailCount(bootInstance.getId());
                ociLogBuilder.buildOpenNoThrow("[{}] 手动触发遇到不可恢复错误已暂停 - TaskId: {}, 实例: {}, 原因: {}",
                        taskType.getLabel(), bootInstance.getBootId(), instanceLabel, res.getMessage());
            }
        } catch (Exception e) {
            log.error("手动触发{}任务异常，实例：{}，原因：{}", taskType.getLabel(), instanceLabel, e.getMessage(), e);
        }
    }

    public void doHandlerSuccess(User user,OracleInstanceDetail instanceData ) {
        //修改开机状态,修改ip
        log.info("当前用户:{},创建实例成功，租户ID:{},区域:{}",
                user.getUserName(), instanceData.getTenantId(), instanceData.getRegion());
        try {
            sendNotification(user.getUserName(), instanceData);
            bootTotalInstanceService.updatePublicIp(user.getBootId(),2,instanceData.getPublicIp());
        } catch (Exception e) {
            log.error("handler database fail,reason:{}",e.getMessage(),e);
        }
    }

    private void sendNotification(String userName, OracleInstanceDetail instanceData) {
        instanceData.setUserName(userName);
        messageFactory.getType(MessageEnum.TELEGRAM).sendMessage(instanceData);
    }


}
