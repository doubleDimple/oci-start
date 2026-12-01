package com.doubledimple.ociserver.service.impl;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.IdUtil;
import com.alibaba.fastjson2.JSON;
import com.doubledimple.dao.entity.BootInstance;
import com.doubledimple.dao.entity.CloudTenancy;
import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.OciComputerInfo;
import com.doubledimple.dao.entity.RegisterDetail;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.BootInstanceRepository;
import com.doubledimple.dao.repository.CloudTenancyRepository;
import com.doubledimple.dao.repository.OciComputerInfoRepository;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.RegisterDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.BootTaskTypeEnum;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.task.CreateInstanceTaskV2;
import com.doubledimple.ociserver.pojo.domain.dto.User;
import com.doubledimple.ociserver.pojo.domain.query.BootInstanceQuery;
import com.doubledimple.ociserver.pojo.dto.OciComputerDto;
import com.doubledimple.ociserver.pojo.enums.AccountTypeEnum;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.pojo.enums.OperationSystemEnum;
import com.doubledimple.ociserver.pojo.request.ImageInfoReq;
import com.doubledimple.ociserver.pojo.response.BootVolumeRes;
import com.doubledimple.ociserver.pojo.response.ImageInfoRes;
import com.doubledimple.ociserver.service.TenantService;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import com.doubledimple.ociserver.pojo.request.UpdateBootInstanceRequest;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.pojo.response.BootInstanceRes;
import com.doubledimple.ociserver.service.BootInstanceService;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciComputerUtils;
import com.doubledimple.ociserver.utils.oracle.OciImageUtils;
import com.oracle.bmc.ospgateway.model.Subscription;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;

import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_CONFIG_STOP_NO_AUTH_TEMPLATE;
import static com.doubledimple.ocicommon.template.MessageTemplate.MESSAGE_CONFIG_SUCCESS_TEMPLATE;
import static com.doubledimple.ociserver.config.constant.GenPojoUtils.bootPojo;
import static java.lang.System.*;

/**
 * @author doubleDimple
 * @date 2024:10:08日 22:14
 */
@Service
@Slf4j
public class BootInstanceServiceImpl implements BootInstanceService {

    public static final int scanInterval = 10;
    public static final int DEFAULT_POLLING_LOOP_TIME = 30;
    public static final int MIN_POLLING_LOOP_TIME = 15;
    public static final int MIN_BOOT_VOLUME_GB = 47;
    public static final int MAX_BOOT_VOLUME_GB = 32768;
    public static final int FREE_TIER_BOOT_VOLUME_LIMIT_GB = 200;

    @Resource
    private BootInstanceRepository bootInstanceRepository;

    @Resource
    private TenantRepository tenantRepository;

    @Resource
    private RegisterDetailRepository registerDetailRepository;

    @Resource
    private OracleInstanceDetailRepository oracleInstanceDetailRepository;

    @Lazy
    @Resource
    private TenantService tenantService;


    @Resource
    MessageFactory messageFactory;

    @Resource
    CreateInstanceTaskV2 createInstanceTask;

    @Resource
    private CloudTenancyRepository cloudTenancyRepository;

    @Resource
    OciComputerInfoRepository ociComputerInfoRepository;

    @Resource
    ThreadPoolExecutor executor;

    @Transactional
    @Override
    public void saveBootInstance(BootInstance bootInstance) {
        String operatingSystem = bootInstance.getOperatingSystem();
        if (StringUtils.isBlank(operatingSystem)){
            OperationSystemEnum defaultSystemType = OperationSystemEnum.getDefaultSystemType();
            bootInstance.setOperatingSystem(defaultSystemType.getType());
            bootInstance.setOperatingSystemVersion(defaultSystemType.getVersion());
        }
        int instanceCount = bootInstance.getInstanceCount();
        List<BootInstance> bootInstances = new ArrayList<>(instanceCount);
        List<OciComputerInfo> ociComputerInfos = new ArrayList<>(instanceCount);
        // 获取当前时间
        LocalDateTime now = LocalDateTime.now();
        //这里执行创建实例的预创建
        Optional<Tenant> byId = tenantRepository.findById(bootInstance.getTenantId());
        if (!byId.isPresent()){
            return;
        }
        Tenant tenant = byId.get();
        OciPermissions.require(tenant, "INSTANCE_CREATE");
        validateBootVolumeDisk(tenant, bootInstance.getDisk(), Math.max(1, instanceCount), true);
        //查询是否存在computerDto,不存在,再重新构建
        User user = bootPojo(tenant, bootInstance);
        Optional<OciComputerInfo> byBootId = ociComputerInfoRepository.findFirstByTenantIdAndArchitectureAndCloudTypeAndRegionOrderByIdDesc(bootInstance.getTenantId(), bootInstance.getArchitecture(), bootInstance.getCloudType(),user.getRegion());
        OciComputerDto ociComputerDto = null;
        if (!byBootId.isPresent()){
            ociComputerDto = OciComputerUtils.buildComputerParam(byId.get(), user);
        }else {
            ociComputerDto = JSON.parseObject(byBootId.get().getComputerCreateJson(), OciComputerDto.class);
        }
        List<OciComputerDto.AvailabilityDomainName> availabilityDomainNameList = ociComputerDto.getAvailabilityDomainNameList();
        if (CollectionUtils.isEmpty(availabilityDomainNameList)){
            log.error("当前租户:{}未获取到可用域信息,此区域可能不支持开机",tenant.getTenancyName());
            throw new RuntimeException("当前租户未获取到可用域信息,请检查你的API或者确认该账号状态");
        }
        for ( int i = 0;i<instanceCount;i++){
            BootInstance bootInstanceAdd = new BootInstance();
            BeanUtils.copyProperties(bootInstance,bootInstanceAdd);
            bootInstanceAdd.setInstanceCount(1);
            String bootId = currentTimeMillis() + IdUtil.randomUUID();
            bootInstanceAdd.setBootId(bootId);
            if (bootInstance.getLoopTime() < 12){
                bootInstanceAdd.setLoopTime(12);
            }
            //计算下次执行时间
            int initialDelay = Math.max(bootInstanceAdd.getLoopTime(), scanInterval);
            Timestamp currentTime = new Timestamp(System.currentTimeMillis());
            Timestamp futureTime = new Timestamp(currentTime.getTime() + initialDelay * 1000L); // 20000毫秒 = 20秒
            bootInstanceAdd.setNextExecutionTime(futureTime);

            bootInstanceAdd.setCreatedAt(now);
            bootInstanceAdd.setUpdatedAt(now);
            bootInstanceAdd.setStatus(1);
            bootInstanceAdd.setTaskType(BootTaskTypeEnum.CREATE.getCode());
            bootInstanceAdd.setLastResetDate(LocalDate.now());

            bootInstances.add(bootInstanceAdd);

            ociComputerDto.setBootIdStr(bootId);
            OciComputerInfo ociComputerInfo = new OciComputerInfo();
            ociComputerInfo.setTenantId(bootInstanceAdd.getTenantId());
            ociComputerInfo.setArchitecture(bootInstanceAdd.getArchitecture());
            ociComputerInfo.setBootIdStr(bootId);
            ociComputerInfo.setComputerCreateJson(JSON.toJSONString(ociComputerDto));
            ociComputerInfo.setRegion(user.getRegion());
            ociComputerInfos.add(ociComputerInfo);
        }
        bootInstanceRepository.saveAll(bootInstances);
        ociComputerInfoRepository.saveAll(ociComputerInfos);

        //发送信息
        CompletableFuture.runAsync(() ->
                messageFactory.getType(MessageEnum.TELEGRAM)
                        .sendMessageTemplate(String.format(MESSAGE_CONFIG_SUCCESS_TEMPLATE,tenant.getUserName(),RegionEnum.getRegionCode( tenant.getRegion()))),executor);
    }

    @Transactional
    @Override
    public BootInstance createResizeTask(Long instanceDetailId, Integer ocpu, Integer memory, Integer loopTime, String dayGap, String remark) {
        if (instanceDetailId == null) {
            throw new IllegalArgumentException("目标实例 ID 不能为空");
        }
        if (ocpu == null || ocpu < 1 || ocpu > 64) {
            throw new IllegalArgumentException("目标 CPU 核心数必须在 1-64 之间");
        }
        if (memory == null || memory < 1 || memory > 512) {
            throw new IllegalArgumentException("目标内存大小必须在 1-512 GB 之间");
        }
        InstanceDetails instanceDetails = oracleInstanceDetailRepository.findById(instanceDetailId)
                .orElseThrow(() -> new IllegalArgumentException("目标实例不存在"));
        validateTargetInstanceForPolling(instanceDetails);

        Tenant tenant = tenantRepository.findById(instanceDetails.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        OciPermissions.require(tenant, BootTaskTypeEnum.RESIZE.getRequiredPermission());

        int effectiveLoopTime = normalizePollingLoopTime(loopTime);
        String effectiveDayGap = StringUtils.isNotBlank(dayGap) ? dayGap.trim() : "0-23";
        LocalDateTime now = LocalDateTime.now();

        List<BootInstance> existing = bootInstanceRepository.findActiveByTaskTypeAndTargetInstanceId(
                BootTaskTypeEnum.RESIZE.getCode(), instanceDetails.getInstanceId());
        BootInstance task;
        if (!CollectionUtils.isEmpty(existing)) {
            task = existing.get(0);
            task.setOcpu(ocpu);
            task.setMemory(memory);
            task.setLoopTime(effectiveLoopTime);
            task.setDayGap(effectiveDayGap);
            task.setTargetInstanceDetailId(instanceDetails.getId());
            task.setTargetInstanceName(instanceDetails.getDisplayName());
            task.setPublicIp(instanceDetails.getPublicIps());
            if (StringUtils.isNotBlank(remark)) {
                task.setRemark(remark.trim());
            }
            task.setStatus(1);
            task.setNextExecutionTime(new Timestamp(System.currentTimeMillis() + 2000L));
            task.setUpdatedAt(now);
        } else {
            task = buildBasePollingTask(instanceDetails, BootTaskTypeEnum.RESIZE, effectiveLoopTime, effectiveDayGap, now);
            task.setOcpu(ocpu);
            task.setMemory(memory);
            task.setRemark(StringUtils.isNotBlank(remark)
                    ? remark.trim()
                    : ("扩容目标: " + ocpu + "C / " + memory + "G"));
        }
        BootInstance saved = bootInstanceRepository.saveAndFlush(task);

        String displayName = StringUtils.defaultIfBlank(instanceDetails.getDisplayName(), instanceDetails.getInstanceId());
        CompletableFuture.runAsync(() -> {
            try {
                String msg = String.format(
                        "🚀 [已创建实例扩容轮询任务]\n账号: %s\n区域: %s\n实例: %s\n目标规格: %dC / %dG\n轮询间隔: %d秒",
                        StringUtils.defaultIfBlank(tenant.getUserName(), tenant.getTenancyName()),
                        RegionEnum.getCodeByName(tenant.getRegion()),
                        displayName,
                        ocpu,
                        memory,
                        effectiveLoopTime);
                messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(msg);
            } catch (Exception ignored) {
                // ignore notification failure
            }
        }, executor);

        return saved;
    }

    @Transactional
    @Override
    public BootInstance createStartTask(Long instanceDetailId, Integer loopTime, String dayGap, String remark) {
        if (instanceDetailId == null) {
            throw new IllegalArgumentException("目标实例 ID 不能为空");
        }
        InstanceDetails instanceDetails = oracleInstanceDetailRepository.findById(instanceDetailId)
                .orElseThrow(() -> new IllegalArgumentException("目标实例不存在"));
        validateTargetInstanceForPolling(instanceDetails);

        Tenant tenant = tenantRepository.findById(instanceDetails.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        OciPermissions.require(tenant, BootTaskTypeEnum.START.getRequiredPermission());

        int effectiveLoopTime = normalizePollingLoopTime(loopTime);
        String effectiveDayGap = StringUtils.isNotBlank(dayGap) ? dayGap.trim() : "0-23";
        LocalDateTime now = LocalDateTime.now();

        List<BootInstance> existing = bootInstanceRepository.findActiveByTaskTypeAndTargetInstanceId(
                BootTaskTypeEnum.START.getCode(), instanceDetails.getInstanceId());
        BootInstance task;
        if (!CollectionUtils.isEmpty(existing)) {
            task = existing.get(0);
            task.setLoopTime(effectiveLoopTime);
            task.setDayGap(effectiveDayGap);
            task.setTargetInstanceDetailId(instanceDetails.getId());
            task.setTargetInstanceName(instanceDetails.getDisplayName());
            task.setPublicIp(instanceDetails.getPublicIps());
            if (StringUtils.isNotBlank(remark)) {
                task.setRemark(remark.trim());
            }
            task.setStatus(1);
            task.setNextExecutionTime(new Timestamp(System.currentTimeMillis() + 2000L));
            task.setUpdatedAt(now);
        } else {
            task = buildBasePollingTask(instanceDetails, BootTaskTypeEnum.START, effectiveLoopTime, effectiveDayGap, now);
            task.setRemark(StringUtils.isNotBlank(remark) ? remark.trim() : "已停机实例轮询启动");
        }
        BootInstance saved = bootInstanceRepository.saveAndFlush(task);

        String displayName = StringUtils.defaultIfBlank(instanceDetails.getDisplayName(), instanceDetails.getInstanceId());
        CompletableFuture.runAsync(() -> {
            try {
                String msg = String.format(
                        "🚀 [已创建停机实例启动轮询任务]\n账号: %s\n区域: %s\n实例: %s\n轮询间隔: %d秒",
                        StringUtils.defaultIfBlank(tenant.getUserName(), tenant.getTenancyName()),
                        RegionEnum.getCodeByName(tenant.getRegion()),
                        displayName,
                        effectiveLoopTime);
                messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(msg);
            } catch (Exception ignored) {
                // ignore notification failure
            }
        }, executor);

        return saved;
    }

    private void validateTargetInstanceForPolling(InstanceDetails instanceDetails) {
        if (StringUtils.isBlank(instanceDetails.getInstanceId())) {
            throw new IllegalArgumentException("目标实例缺少 OCID，请先同步实例列表");
        }
        String state = instanceDetails.getState() != null ? instanceDetails.getState().trim().toUpperCase(Locale.ROOT) : "";
        if ("TERMINATED".equals(state) || "TERMINATING".equals(state)) {
            throw new IllegalArgumentException("目标实例已终止，无法创建轮询任务");
        }
    }

    private int normalizePollingLoopTime(Integer loopTime) {
        if (loopTime == null || loopTime <= 0) {
            return DEFAULT_POLLING_LOOP_TIME;
        }
        return Math.max(MIN_POLLING_LOOP_TIME, loopTime);
    }

    private BootInstance buildBasePollingTask(
            InstanceDetails instanceDetails,
            BootTaskTypeEnum taskType,
            int loopTime,
            String dayGap,
            LocalDateTime now) {
        BootInstance task = new BootInstance();
        task.setBootId(currentTimeMillis() + IdUtil.randomUUID());
        task.setTenantId(instanceDetails.getTenantId());
        task.setTaskType(taskType.getCode());
        task.setTargetInstanceDetailId(instanceDetails.getId());
        task.setTargetInstanceId(instanceDetails.getInstanceId());
        task.setTargetInstanceName(instanceDetails.getDisplayName());
        task.setArchitecture(resolveInstanceArchitecture(instanceDetails));
        task.setOcpu(instanceDetails.getOcpus() != null && instanceDetails.getOcpus() > 0 ? instanceDetails.getOcpus() : 1);
        task.setMemory(instanceDetails.getMemoryInGBs() != null && instanceDetails.getMemoryInGBs() > 0 ? instanceDetails.getMemoryInGBs() : 1);
        task.setDisk(instanceDetails.getBootVolumeSizeInGBs() != null && instanceDetails.getBootVolumeSizeInGBs() > 0
                ? instanceDetails.getBootVolumeSizeInGBs().intValue() : 50);
        task.setLoopTime(loopTime);
        task.setInstanceCount(1);
        task.setStatus(1);
        task.setRootPassword("");
        task.setPublicIp(instanceDetails.getPublicIps());
        task.setCloudType(1);
        task.setDayGap(dayGap);
        task.setNextExecutionTime(new Timestamp(System.currentTimeMillis() + 2000L));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setLastResetDate(LocalDate.now());
        return task;
    }

    private String resolveInstanceArchitecture(InstanceDetails instanceDetails) {
        if (StringUtils.isNotBlank(instanceDetails.getArchitecture())) {
            return instanceDetails.getArchitecture().trim();
        }
        String shape = StringUtils.defaultString(instanceDetails.getShape()).toUpperCase(Locale.ROOT);
        if (shape.contains(".A1.") || shape.contains(".A2.") || shape.contains("ARM")) {
            return "ARM";
        }
        return "AMD";
    }

    @Override
    public List<BootInstance> getAllTenants(long tenantId) {
        return bootInstanceRepository.queryBootInstanceByTenantId(tenantId);
    }

    @Transactional
    @Override
    public void startInstance(BootInstance bootInstance) {
        BootInstance stored = bootInstanceRepository.findById(bootInstance.getId())
                .orElseThrow(() -> new IllegalArgumentException("任务不存在"));
        Tenant tenant = tenantRepository.findById(stored.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        BootTaskTypeEnum taskType = BootTaskTypeEnum.from(stored.getTaskType());
        OciPermissions.require(tenant, taskType.getRequiredPermission());
        User user = bootPojo(tenant, stored);

        bootInstanceRepository.updateBootInstanceStatusById(stored.getId(),1);
        bootInstanceRepository.flush();

        //推送信息
        if (taskType.isCreate()) {
            CompletableFuture.runAsync(() ->
                    messageFactory.getType(MessageEnum.TELEGRAM)
                            .sendMessageTemplate(String.format(MESSAGE_CONFIG_SUCCESS_TEMPLATE,user.getUserName(),user.getRegion())));
        } else {
            String instanceLabel = StringUtils.defaultIfBlank(stored.getTargetInstanceName(), stored.getTargetInstanceId());
            CompletableFuture.runAsync(() -> {
                try {
                    messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(
                            String.format("▶️ [已恢复%s任务]\n账号: %s\n区域: %s\n实例: %s",
                                    taskType.getLabel(),
                                    StringUtils.defaultIfBlank(tenant.getUserName(), tenant.getTenancyName()),
                                    RegionEnum.getCodeByName(tenant.getRegion()),
                                    instanceLabel));
                } catch (Exception ignored) {
                    // ignore
                }
            });
        }
    }

    @Transactional
    @Override
    public void stopBoot(BootInstance bootInstance) {

        User user = bootPojo(
                tenantRepository.findById(bootInstance.getTenantId()).get(),
                bootInstance);

        //taskRepository.deleteTask(bootInstance.getBootId());
        createInstanceTask.deleteTask(bootInstance.getBootId());

        //修改为未开机
        bootInstanceRepository.updateBootInstanceStatusById(bootInstance.getId(),0);
        bootInstanceRepository.flush();

        //taskRepository.doCommandTask();
        //createInstanceTask.loadAllPendingTasks();


        //CompletableFuture.runAsync(() ->messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_CONFIG_STOP_TEMPLATE,user.getUserName(),user.getUniqueStrId())));

    }

    @Transactional
    @Override
    public void autoStopBoot(BootInstance bootInstance,String err) {

        User user = bootPojo(
                tenantRepository.findById(bootInstance.getTenantId()).get(),
                bootInstance);

        //taskRepository.deleteTask(bootInstance.getBootId());
        createInstanceTask.deleteTask(bootInstance.getBootId());

        //修改为未开机
        bootInstanceRepository.updateBootInstanceStatusById(bootInstance.getId(),0);
        bootInstanceRepository.flush();

        //taskRepository.doCommandTask();
        //createInstanceTask.loadAllPendingTasks();

        CompletableFuture.runAsync(() ->messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_CONFIG_STOP_NO_AUTH_TEMPLATE,user.getUserName(),user.getUniqueStrId(), err)));

    }

    @Transactional
    @Override
    public void deleteBoot(BootInstance bootInstance) {
        User user = null;
        try {
            user = bootPojo(
                    tenantRepository.findById(bootInstance.getTenantId()).get(),
                    bootInstance);
        } catch (Exception e) {
            log.warn("用户不存在,后续继续删除,原因为:{}",e.getMessage());
        }
        createInstanceTask.deleteTask(bootInstance.getBootId());
        bootInstanceRepository.delete(bootInstance);
        bootInstanceRepository.flush();
        ociComputerInfoRepository.findByBootIdStr(bootInstance.getBootId()).ifPresent(ociComputerInfo -> ociComputerInfoRepository.deleteById(ociComputerInfo.getId()));
        /*try {
            if (user != null){
                messageFactory.getType(MessageEnum.TELEGRAM).sendMessageTemplate(String.format(MESSAGE_CONFIG_STOP_TEMPLATE,user.getUserName(),user.getUniqueStrId()));
            }
        } catch (Exception e) {
            log.warn("消息发送失败,原因为:{}",e.getMessage());
        }*/
    }

    @Override
    public Page<BootInstanceRes> getAllBoots(int page,int size) {
        Pageable pageable = PageRequest.of(page, size);
        //Page<BootInstance> content = bootInstanceRepository.findAll(pageable);
        //log.info(JSON.toJSONString( content.getContent()));
        Page<BootInstance> content = bootInstanceRepository.findAllGroupedWithSumAddCount(null,pageable);
        return doResult(content);
    }

    @Override
    public Page<BootInstanceRes> findBootInstances(BootInstanceQuery query, Pageable pageable) {
        /*Specification<BootInstance> spec = (root, criteriaQuery, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            if (null != query.getTenantId()) {
                predicates.add(cb.equal(root.get("tenantId"), query.getTenantId()));
            }
            return predicates.isEmpty() ? null : cb.and(predicates.toArray(new Predicate[0]));
        };*/
        //Page<BootInstance> content = bootInstanceRepository.findAll(spec, pageable);
        return doResult(bootInstanceRepository.findAllGroupedWithSumAddCount(query.getTenantId(), pageable));
    }

    @Override
    public ApiResponse updateBootInstance(UpdateBootInstanceRequest request) {
        if (request == null || StringUtils.isBlank(request.getId())) {
            return ApiResponse.error("任务 ID 不能为空");
        }
        if (request.getLoopTime() == null || request.getLoopTime() <= 0) {
            return ApiResponse.error("循环时间必须大于0");
        }

        // 1. 查询任务并校验权限
        BootInstance instance = bootInstanceRepository.findById(Long.valueOf(request.getId()))
                .orElseThrow(() -> new RuntimeException("任务不存在"));
        Tenant tenant = tenantRepository.findById(instance.getTenantId())
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        BootTaskTypeEnum taskType = BootTaskTypeEnum.from(instance.getTaskType());
        OciPermissions.require(tenant, taskType.getRequiredPermission());

        int effectiveLoopTime = request.getLoopTime();
        if (taskType.isCreate()) {
            if (request.getOcpu() == null || request.getOcpu() <= 0) {
                return ApiResponse.error("OCPU必须大于0");
            }
            if (request.getMemory() == null || request.getMemory() <= 0) {
                return ApiResponse.error("内存必须大于0");
            }
            if (request.getDisk() == null || request.getDisk() < MIN_BOOT_VOLUME_GB) {
                return ApiResponse.error("引导卷容量不能低于 " + MIN_BOOT_VOLUME_GB + " GB");
            }
            if (request.getDisk() > MAX_BOOT_VOLUME_GB) {
                return ApiResponse.error("引导卷容量不能超过 " + MAX_BOOT_VOLUME_GB + " GB");
            }
            if (StringUtils.isBlank(request.getRootPassword())) {
                return ApiResponse.error("Root密码不能为空");
            }
            try {
                validateBootVolumeDisk(tenant, request.getDisk(), 1, false);
            } catch (IllegalArgumentException e) {
                return ApiResponse.error(e.getMessage());
            }
        } else {
            effectiveLoopTime = Math.max(MIN_POLLING_LOOP_TIME, request.getLoopTime());
            if (taskType.isResize()) {
                if (request.getOcpu() == null || request.getOcpu() < 1 || request.getOcpu() > 64) {
                    return ApiResponse.error("目标 CPU 核心数必须在 1-64 之间");
                }
                if (request.getMemory() == null || request.getMemory() < 1 || request.getMemory() > 512) {
                    return ApiResponse.error("目标内存大小必须在 1-512 GB 之间");
                }
            }
        }

        // 2. 计算下次执行时间
        Timestamp currentTime = new Timestamp(System.currentTimeMillis());
        Timestamp oldNextExecutionTime = instance.getNextExecutionTime();

        if (oldNextExecutionTime == null) {
            int initialDelay = Math.max(effectiveLoopTime, scanInterval);
            instance.setNextExecutionTime(new Timestamp(currentTime.getTime() + initialDelay * 1000L));
        } else if (effectiveLoopTime < instance.getLoopTime()) {
            long remainSeconds = (oldNextExecutionTime.getTime() - currentTime.getTime()) / 1000;
            if (remainSeconds > effectiveLoopTime) {
                int initialDelay = Math.max(effectiveLoopTime, scanInterval);
                instance.setNextExecutionTime(new Timestamp(currentTime.getTime() + initialDelay * 1000L));
            } else {
                instance.setNextExecutionTime(oldNextExecutionTime);
            }
        } else {
            instance.setNextExecutionTime(oldNextExecutionTime);
        }

        // 3. 更新任务配置
        if (taskType.isCreate()) {
            instance.setOcpu(request.getOcpu());
            instance.setMemory(request.getMemory());
            instance.setDisk(request.getDisk());
            instance.setRootPassword(request.getRootPassword());
        } else if (taskType.isResize()) {
            instance.setOcpu(request.getOcpu());
            instance.setMemory(request.getMemory());
        }
        instance.setLoopTime(effectiveLoopTime);
        instance.setUpdatedAt(LocalDateTime.now());
        if (StringUtils.isNotBlank(request.getDayGap())) {
            instance.setDayGap(request.getDayGap());
        }

        // 4. 保存更新
        try {
            bootInstanceRepository.saveAndFlush(instance);
            createInstanceTask.updateTaskInterval(instance.getBootId(), effectiveLoopTime);
            return ApiResponse.success("success");
        } catch (Exception e) {
            log.error("更新任务配置失败", e);
            return ApiResponse.error("更新失败: " + e.getMessage());
        }
    }

    @Override
    public long countByStatus(int i) {
        return bootInstanceRepository.countByStatus(i);
    }

    @Override
    public Page<BootInstanceRes> getBootsByTenantId(String tenantId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size);
        // 根据tenantId查询
        //Page<BootInstance> content = bootInstanceRepository.findByTenantId(Long.valueOf(tenantId), pageable);
        Page<BootInstance> content = bootInstanceRepository.findAllGroupedWithSumAddCount(Long.valueOf(tenantId), pageable);
        return doResult(content);
    }

    @Override
    public List<ImageInfoRes> querySystemImage(ImageInfoReq imageInfoReq) {
        try {
            return tenantRepository.findById(Long.valueOf(imageInfoReq.getTenantId()))
                    .map(tenant -> OciImageUtils.listImagesByShape(tenant, imageInfoReq.getShapeType()))
                    .orElse(Collections.emptyList());
        } catch (Exception e) {
            log.warn("query system image fail, reason: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    public void batchInitFailCount() {
        bootInstanceRepository.batchInitFailCount();
    }

    @Override
    public Page<BootInstanceRes> findAllWithTenantInfo(String tenantId,Pageable pageable) {
        Long tenantIdLong = null;
        if (StringUtils.isNotBlank(tenantId)){
            tenantIdLong = Long.valueOf(tenantId);
        }
        Page<BootInstance> content = bootInstanceRepository.findAllWithTenantInfo(tenantIdLong, pageable);
        return doResult(content);
    }

    @Override
    public Map<String, Object> getBootVolumeQuota(String tenantId) {
        if (StringUtils.isBlank(tenantId)) {
            throw new IllegalArgumentException("租户ID不能为空");
        }
        Long id;
        try {
            id = Long.valueOf(tenantId.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("租户ID格式无效");
        }
        Tenant tenant = tenantRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        OciPermissions.require(tenant, "BASIC_READ");
        Tenant root = resolveRootTenant(tenant);
        String accountPlan = resolveAccountPlan(tenant, root);
        boolean freeTier = "FREE_TIER".equals(accountPlan);
        BootVolumeUsage usage = calculateUsedBootVolume(root, tenant, freeTier);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenantId", String.valueOf(tenant.getId()));
        payload.put("accountPlan", accountPlan);
        payload.put("freeTier", freeTier);
        payload.put("minBootVolumeGb", MIN_BOOT_VOLUME_GB);
        payload.put("maxBootVolumeGb", freeTier ? FREE_TIER_BOOT_VOLUME_LIMIT_GB : MAX_BOOT_VOLUME_GB);
        payload.put("freeTierTotalLimitGb", FREE_TIER_BOOT_VOLUME_LIMIT_GB);
        payload.put("usedBootVolumeGb", usage.usedGb);
        payload.put("remainingFreeGb", freeTier ? Math.max(0L, FREE_TIER_BOOT_VOLUME_LIMIT_GB - usage.usedGb) : null);
        payload.put("activeVolumeCount", usage.activeVolumeCount);
        payload.put("source", usage.source);
        payload.put("cloudChecked", usage.cloudChecked);
        return payload;
    }

    private Tenant resolveRootTenant(Tenant tenant) {
        Long parentId = tenant.getParenId();
        if (parentId != null && parentId > 0L && !parentId.equals(tenant.getId())) {
            return tenantRepository.findById(parentId).orElse(tenant);
        }
        return tenant;
    }

    private String resolveAccountPlan(Tenant tenant, Tenant root) {
        Optional<RegisterDetail> detailOpt = registerDetailRepository.findForTenant(root.getId(), root.getTenantId());
        if (!detailOpt.isPresent() && !root.getId().equals(tenant.getId())) {
            detailOpt = registerDetailRepository.findForTenant(tenant.getId(), tenant.getTenantId());
        }
        if (detailOpt.isPresent() && detailOpt.get().getPlanType() != null) {
            Subscription.PlanType planType = detailOpt.get().getPlanType();
            if (Subscription.PlanType.FreeTier.equals(planType)) {
                return "FREE_TIER";
            }
            if (Subscription.PlanType.Payg.equals(planType)) {
                return "PAID";
            }
        }
        String storedType = StringUtils.isNotBlank(root.getAccountType()) ? root.getAccountType() : tenant.getAccountType();
        if (StringUtils.isNotBlank(storedType)) {
            String normalized = storedType.trim().toUpperCase(Locale.ROOT);
            if (AccountTypeEnum.FREE_ACCOUNT.getType().equals(normalized) || "FREE_TIER".equals(normalized)) {
                return "FREE_TIER";
            }
            if (AccountTypeEnum.UPGRADE_ACCOUNT.getType().equals(normalized) || "PAYG".equals(normalized) || "PAID".equals(normalized)) {
                return "PAID";
            }
            if (AccountTypeEnum.TRIAL_PAID_ACCOUNT.getType().equals(normalized)) {
                return "TRIAL";
            }
            if (AccountTypeEnum.MANY_REGION_ACCOUNT.getType().equals(normalized)) {
                return "MULTI_REGION";
            }
        }
        return "UNKNOWN";
    }

    private void validateBootVolumeDisk(Tenant tenant, int disk, int instanceCount, boolean allowCloudQuery) {
        if (disk < MIN_BOOT_VOLUME_GB) {
            throw new IllegalArgumentException("引导卷容量最小不能低于 " + MIN_BOOT_VOLUME_GB + " GB（硬性规定）");
        }
        if (disk > MAX_BOOT_VOLUME_GB) {
            throw new IllegalArgumentException("引导卷容量不能超过 " + MAX_BOOT_VOLUME_GB + " GB");
        }
        Tenant root = resolveRootTenant(tenant);
        String accountPlan = resolveAccountPlan(tenant, root);
        if (!"FREE_TIER".equals(accountPlan)) {
            return;
        }
        if (disk > FREE_TIER_BOOT_VOLUME_LIMIT_GB) {
            throw new IllegalArgumentException("免费账号单台引导卷容量上限为 " + FREE_TIER_BOOT_VOLUME_LIMIT_GB + " GB");
        }
        int safeCount = Math.max(1, instanceCount);
        long requestedTotal = (long) disk * safeCount;
        BootVolumeUsage usage = calculateUsedBootVolume(root, tenant, allowCloudQuery);
        long remaining = Math.max(0L, FREE_TIER_BOOT_VOLUME_LIMIT_GB - usage.usedGb);
        if (usage.usedGb + requestedTotal > FREE_TIER_BOOT_VOLUME_LIMIT_GB) {
            if (remaining < MIN_BOOT_VOLUME_GB) {
                throw new IllegalArgumentException(
                        "免费账号免费引导卷总上限为 " + FREE_TIER_BOOT_VOLUME_LIMIT_GB + " GB，当前已用 "
                                + usage.usedGb + " GB，剩余 " + remaining + " GB（不足最低 " + MIN_BOOT_VOLUME_GB
                                + " GB），请先清理闲置实例或引导卷");
            }
            throw new IllegalArgumentException(
                    "免费账号免费引导卷总上限为 " + FREE_TIER_BOOT_VOLUME_LIMIT_GB + " GB：当前已用 "
                            + usage.usedGb + " GB，剩余可用 " + remaining + " GB，本次申请 "
                            + safeCount + " × " + disk + " GB = " + requestedTotal + " GB 已超出上限");
        }
    }

    private BootVolumeUsage calculateUsedBootVolume(Tenant root, Tenant targetRegion, boolean allowCloudQuery) {
        if (allowCloudQuery) {
            try {
                List<BootVolumeRes> volumes = tenantService.getAllBootVolumes(String.valueOf(targetRegion.getId()));
                if (volumes != null) {
                    long sum = 0L;
                    for (BootVolumeRes vol : volumes) {
                        if (vol != null && vol.getSizeInGBs() != null && vol.getSizeInGBs() > 0L) {
                            sum += vol.getSizeInGBs();
                        }
                    }
                    return new BootVolumeUsage(sum, volumes.size(), "cloud", true);
                }
            } catch (Exception e) {
                log.debug("Cloud boot volume quota check fell back to local cache for tenant {}: {}", targetRegion.getId(), e.getMessage());
            }
        }
        Set<Long> tenantIds = new HashSet<>();
        tenantIds.add(root.getId());
        tenantIds.add(targetRegion.getId());
        List<Tenant> children = tenantRepository.findByParenId(root.getId());
        if (!CollectionUtils.isEmpty(children)) {
            for (Tenant child : children) {
                if (child != null && child.getId() != null) {
                    tenantIds.add(child.getId());
                }
            }
        }
        long usedGb = 0L;
        int activeCount = 0;
        Set<String> seenVolumeIds = new HashSet<>();
        for (Long tid : tenantIds) {
            List<InstanceDetails> instances = oracleInstanceDetailRepository.findByTenantId(tid);
            if (CollectionUtils.isEmpty(instances)) {
                continue;
            }
            for (InstanceDetails ins : instances) {
                if (ins == null) {
                    continue;
                }
                String state = ins.getState() != null ? ins.getState().trim().toUpperCase(Locale.ROOT) : "";
                if ("TERMINATED".equals(state) || "TERMINATING".equals(state)) {
                    continue;
                }
                if (StringUtils.isNotBlank(ins.getBootVolumeId()) && !seenVolumeIds.add(ins.getBootVolumeId())) {
                    continue;
                }
                long size = ins.getBootVolumeSizeInGBs() != null && ins.getBootVolumeSizeInGBs() > 0L
                        ? ins.getBootVolumeSizeInGBs()
                        : 0L;
                if (size > 0L) {
                    usedGb += size;
                    activeCount++;
                }
            }
        }
        return new BootVolumeUsage(usedGb, activeCount, "local", false);
    }

    private static final class BootVolumeUsage {
        private final long usedGb;
        private final int activeVolumeCount;
        private final String source;
        private final boolean cloudChecked;

        private BootVolumeUsage(long usedGb, int activeVolumeCount, String source, boolean cloudChecked) {
            this.usedGb = usedGb;
            this.activeVolumeCount = activeVolumeCount;
            this.source = source;
            this.cloudChecked = cloudChecked;
        }
    }


    private Page<BootInstanceRes> doResult(Page<BootInstance> content){
        List<BootInstanceRes> bootInstanceRes = new ArrayList<>();

        if (CollectionUtil.isNotEmpty(content)) {
            for (BootInstance bootInstance : content) {
                BootInstanceRes bootInstanceUpdate = new BootInstanceRes();
                BeanUtils.copyProperties(bootInstance, bootInstanceUpdate);
                Optional<Tenant> optional = tenantRepository.findById(bootInstance.getTenantId());
                if (optional.isPresent()) {
                    Tenant tenant = optional.get();
                    Optional<CloudTenancy> byTenancyNameAndType = cloudTenancyRepository.findByTenancyNameAndType(tenant.getTenancy(), 1);
                    if (byTenancyNameAndType.isPresent()){
                        bootInstanceUpdate.setDefName(byTenancyNameAndType.get().getDefName());
                    }else {
                        bootInstanceUpdate.setDefName("未设置");
                    }
                    String tenancyName = tenant.getTenancyName();
                    if (StringUtils.isBlank(tenancyName)){
                        bootInstanceUpdate.setTenancyName(bootInstanceUpdate.getDefName());
                    }else{
                        bootInstanceUpdate.setTenancyName(tenancyName);
                    }
                    bootInstanceUpdate.setUserName(tenant.getUserName());
                    bootInstanceUpdate.setRegionName(RegionEnum.getNameSimple(tenant.getRegion()));
                }else{
                    bootInstanceUpdate.setDefName("未设置");
                    bootInstanceUpdate.setTenancyName("未设置");
                    bootInstanceUpdate.setUserName("未设置");
                    bootInstanceUpdate.setRegionName("未知");
                }
                BootTaskTypeEnum taskType = BootTaskTypeEnum.from(bootInstance.getTaskType());
                bootInstanceUpdate.setTaskType(taskType.getCode());
                bootInstanceUpdate.setAddCount(Math.max(0, bootInstance.getAddCount() - bootInstance.getSuccessCount()));
                bootInstanceUpdate.setRecordCount(bootInstance.getAddCount());
                bootInstanceUpdate.setCreateAtStr(bootInstance.getFormattedCreatedAt());
                long l;
                if (taskType.isCreate()) {
                    l = bootInstanceRepository.countRunningCreateTasksByTenantIdAndArchitecture(
                            bootInstance.getTenantId(), bootInstance.getArchitecture());
                } else {
                    l = bootInstanceRepository.countRunningByTenantAndTaskTypeAndTarget(
                            bootInstance.getTenantId(), taskType.getCode(), bootInstance.getTargetInstanceId());
                }
                boolean b = l > 0;
                bootInstanceUpdate.setOpenBootFlag(b);
                bootInstanceUpdate.setExecutingCount(l);
                bootInstanceRes.add(bootInstanceUpdate);
            }
            return new PageImpl<>(bootInstanceRes, content.getPageable(), content.getTotalElements());
        } else {
            return new PageImpl<>(bootInstanceRes, content.getPageable(), content.getTotalElements());
        }
    }
}
