package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.BootInstance;
import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.ocicommon.enums.BootTaskTypeEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.InstanceShapeConfig;
import com.oracle.bmc.core.model.UpdateInstanceDetails;
import com.oracle.bmc.core.model.UpdateInstanceShapeConfigDetails;
import com.oracle.bmc.core.requests.GetInstanceRequest;
import com.oracle.bmc.core.requests.InstanceActionRequest;
import com.oracle.bmc.core.requests.UpdateInstanceRequest;
import com.oracle.bmc.core.responses.GetInstanceResponse;
import com.oracle.bmc.core.responses.InstanceActionResponse;
import com.oracle.bmc.core.responses.UpdateInstanceResponse;
import com.oracle.bmc.model.BmcException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * 已有实例轮询任务执行器：
 * - {@link BootTaskTypeEnum#RESIZE}: 轮询调用 updateInstance 调整已有实例 OCPU / 内存，容忍 Out of host capacity / 429
 * - {@link BootTaskTypeEnum#START}: 轮询调用 instanceAction(START) 启动已停机实例，容忍 Out of host capacity / 429
 */
@Service
@Slf4j
public class OciInstancePollingExecutor {

    public enum AttemptStatus {
        /** 目标操作已成功或实例已处于目标状态 */
        SUCCEEDED,
        /** 容量不足 / 限流 / 过渡态 / 瞬时网络抖动：静默等待下个周期 */
        RETRY_LATER,
        /** 不可恢复错误（实例已销毁 / 参数非法 / 配额超限 / 鉴权失败）：自动暂停并告警 */
        FATAL_PAUSE
    }

    public static final class PollingAttemptResult {
        private final AttemptStatus status;
        private final String message;
        private final Integer ocpus;
        private final Integer memoryGb;
        private final String instanceState;

        private PollingAttemptResult(AttemptStatus status, String message, Integer ocpus, Integer memoryGb, String instanceState) {
            this.status = status;
            this.message = message;
            this.ocpus = ocpus;
            this.memoryGb = memoryGb;
            this.instanceState = instanceState;
        }

        public static PollingAttemptResult succeeded(String message, Integer ocpus, Integer memoryGb, String instanceState) {
            return new PollingAttemptResult(AttemptStatus.SUCCEEDED, message, ocpus, memoryGb, instanceState);
        }

        public static PollingAttemptResult retryLater(String message) {
            return new PollingAttemptResult(AttemptStatus.RETRY_LATER, message, null, null, null);
        }

        public static PollingAttemptResult fatalPause(String message) {
            return new PollingAttemptResult(AttemptStatus.FATAL_PAUSE, message, null, null, null);
        }

        public AttemptStatus getStatus() {
            return status;
        }

        public String getMessage() {
            return message;
        }

        public Integer getOcpus() {
            return ocpus;
        }

        public Integer getMemoryGb() {
            return memoryGb;
        }

        public String getInstanceState() {
            return instanceState;
        }
    }

    private final OracleInstanceDetailRepository instanceDetailRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeFactory;

    @Autowired
    public OciInstancePollingExecutor(OracleInstanceDetailRepository instanceDetailRepository) {
        this(
                instanceDetailRepository,
                OciUtils::getProvider,
                provider -> ComputeClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciInstancePollingExecutor(
            OracleInstanceDetailRepository instanceDetailRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeFactory) {
        this.instanceDetailRepository = instanceDetailRepository;
        this.providerFactory = providerFactory;
        this.computeFactory = computeFactory;
    }

    public PollingAttemptResult executeAttempt(BootInstance task, Tenant tenant) {
        if (task == null || tenant == null) {
            return PollingAttemptResult.fatalPause("任务或租户信息缺失");
        }
        BootTaskTypeEnum taskType = BootTaskTypeEnum.from(task.getTaskType());
        if (taskType.isCreate()) {
            return PollingAttemptResult.fatalPause("新建抢机任务不通过已有实例轮询执行器处理");
        }

        OciPermissions.require(tenant, taskType.getRequiredPermission());

        InstanceDetails localDetail = resolveLocalInstance(task);
        String instanceOcid = StringUtils.isNotBlank(task.getTargetInstanceId())
                ? task.getTargetInstanceId().trim()
                : (localDetail != null ? StringUtils.trimToNull(localDetail.getInstanceId()) : null);
        if (StringUtils.isBlank(instanceOcid)) {
            return PollingAttemptResult.fatalPause("目标实例 OCID 缺失，已自动暂停");
        }

        Compute compute = null;
        TenantProxyBinder.applyForTenant(tenant);
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            compute = computeFactory.apply(provider);

            GetInstanceResponse getResp = compute.getInstance(
                    GetInstanceRequest.builder().instanceId(instanceOcid).build());
            Instance remote = getResp != null ? getResp.getInstance() : null;
            if (remote == null) {
                return PollingAttemptResult.fatalPause("未查询到目标实例信息，已自动暂停");
            }

            Instance.LifecycleState state = remote.getLifecycleState();
            if (state == Instance.LifecycleState.Terminated || state == Instance.LifecycleState.Terminating) {
                syncLocalInstance(localDetail, remote, null, null, state.getValue());
                return PollingAttemptResult.fatalPause("目标实例已终止(" + state.getValue() + ")，已自动暂停");
            }

            if (taskType.isResize()) {
                return executeResizeAttempt(compute, task, localDetail, remote, instanceOcid, state);
            }
            return executeStartAttempt(compute, localDetail, remote, instanceOcid, state);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (Exception e) {
            return classifyException(e);
        } finally {
            closeQuietly(compute);
            TenantProxyBinder.clear();
        }
    }

    private PollingAttemptResult executeResizeAttempt(
            Compute compute,
            BootInstance task,
            InstanceDetails localDetail,
            Instance remote,
            String instanceOcid,
            Instance.LifecycleState state) {
        int targetOcpu = task.getOcpu();
        int targetMemory = task.getMemory();
        if (targetOcpu <= 0 || targetMemory <= 0) {
            return PollingAttemptResult.fatalPause("目标 CPU 或内存配置无效(" + targetOcpu + "C/" + targetMemory + "G)");
        }

        InstanceShapeConfig shapeConfig = remote.getShapeConfig();
        if (shapeConfig != null && shapeConfig.getOcpus() != null && shapeConfig.getMemoryInGBs() != null) {
            int currentOcpu = Math.round(shapeConfig.getOcpus());
            int currentMem = Math.round(shapeConfig.getMemoryInGBs());
            if (currentOcpu >= targetOcpu && currentMem >= targetMemory) {
                syncLocalInstance(localDetail, remote, currentOcpu, currentMem, state != null ? state.getValue() : null);
                return PollingAttemptResult.succeeded(
                        "实例规格已达到目标(" + currentOcpu + "C / " + currentMem + "G)，轮询自动完成",
                        currentOcpu, currentMem, state != null ? state.getValue() : null);
            }
        }

        if (isTransitionalState(state)) {
            return PollingAttemptResult.retryLater(
                    "实例当前处于过渡状态(" + state.getValue() + ")，等待状态稳定后重试");
        }

        String shape = StringUtils.isNotBlank(remote.getShape())
                ? remote.getShape()
                : (localDetail != null ? localDetail.getShape() : null);
        if (StringUtils.isBlank(shape)) {
            return PollingAttemptResult.fatalPause("无法识别目标实例 Shape，已自动暂停");
        }

        UpdateInstanceShapeConfigDetails configDetails = UpdateInstanceShapeConfigDetails.builder()
                .ocpus((float) targetOcpu)
                .memoryInGBs((float) targetMemory)
                .build();
        UpdateInstanceDetails updateDetails = UpdateInstanceDetails.builder()
                .shape(shape)
                .shapeConfig(configDetails)
                .build();
        UpdateInstanceRequest updateRequest = UpdateInstanceRequest.builder()
                .instanceId(instanceOcid)
                .updateInstanceDetails(updateDetails)
                .build();

        UpdateInstanceResponse response = compute.updateInstance(updateRequest);
        Instance updated = response != null ? response.getInstance() : remote;
        String newState = updated != null && updated.getLifecycleState() != null
                ? updated.getLifecycleState().getValue()
                : (state != null ? state.getValue() : null);
        syncLocalInstance(localDetail, updated, targetOcpu, targetMemory, newState);
        return PollingAttemptResult.succeeded(
                "扩容请求已被云端受理，目标规格 " + targetOcpu + "C / " + targetMemory + "G",
                targetOcpu, targetMemory, newState);
    }

    private PollingAttemptResult executeStartAttempt(
            Compute compute,
            InstanceDetails localDetail,
            Instance remote,
            String instanceOcid,
            Instance.LifecycleState state) {
        if (state == Instance.LifecycleState.Running) {
            syncLocalInstance(localDetail, remote, null, null, Instance.LifecycleState.Running.getValue());
            return PollingAttemptResult.succeeded(
                    "目标实例已处于运行中(RUNNING)，轮询自动完成",
                    null, null, Instance.LifecycleState.Running.getValue());
        }

        if (isTransitionalState(state)) {
            return PollingAttemptResult.retryLater(
                    "实例当前处于过渡状态(" + state.getValue() + ")，等待状态稳定后重试");
        }

        if (state != Instance.LifecycleState.Stopped) {
            String stateName = state != null ? state.getValue() : "UNKNOWN";
            return PollingAttemptResult.retryLater("实例当前状态为 " + stateName + "，等待下个周期重试");
        }

        InstanceActionResponse response = compute.instanceAction(
                InstanceActionRequest.builder()
                        .instanceId(instanceOcid)
                        .action("START")
                        .build());
        Instance started = response != null ? response.getInstance() : remote;
        syncLocalInstance(localDetail, started, null, null, Instance.LifecycleState.Running.getValue());
        return PollingAttemptResult.succeeded(
                "停机实例启动请求已被云端受理，正在开机",
                null, null, Instance.LifecycleState.Running.getValue());
    }

    static PollingAttemptResult classifyException(Throwable error) {
        Throwable root = unwrap(error);
        if (root instanceof BmcException) {
            BmcException bmc = (BmcException) root;
            int code = bmc.getStatusCode();
            String serviceCode = StringUtils.defaultString(bmc.getServiceCode());
            String message = StringUtils.defaultString(bmc.getMessage());
            String combined = (serviceCode + " " + message).toLowerCase(Locale.ROOT);

            if (isCapacityOrThrottle(code, combined)) {
                return PollingAttemptResult.retryLater(
                        StringUtils.isNotBlank(message) ? message : ("云端暂时无容量或限流(" + code + ")"));
            }
            if (code == 409) {
                return PollingAttemptResult.retryLater("实例存在进行中的云端操作(409)，等待下个周期重试");
            }
            if (code == 500 || code == 502 || code == 503 || code == 504 || code <= 0) {
                return PollingAttemptResult.retryLater(
                        StringUtils.isNotBlank(message) ? message : ("云端瞬时异常(" + code + ")，下个周期重试"));
            }
            if (code == 401 || code == 403) {
                return PollingAttemptResult.fatalPause("API 鉴权或权限不足(" + code + "): " + message);
            }
            if (code == 404) {
                return PollingAttemptResult.fatalPause("目标实例不存在或无权限访问(404): " + message);
            }
            return PollingAttemptResult.fatalPause(
                    "请求被云端拒绝(" + code + (StringUtils.isNotBlank(serviceCode) ? "/" + serviceCode : "") + "): " + message);
        }

        if (isTransientNetworkError(error)) {
            return PollingAttemptResult.retryLater("网络暂时不可达: " + StringUtils.defaultString(root.getMessage()));
        }

        return PollingAttemptResult.fatalPause(
                "执行异常: " + StringUtils.defaultIfBlank(root.getMessage(), root.getClass().getSimpleName()));
    }

    private static boolean isCapacityOrThrottle(int statusCode, String lowerCombined) {
        if (statusCode == 429) {
            return true;
        }
        return lowerCombined.contains("out of host capacity")
                || lowerCombined.contains("out of capacity")
                || lowerCombined.contains("insufficient capacity")
                || lowerCombined.contains("toomanyrequests")
                || lowerCombined.contains("too many requests");
    }

    private static boolean isTransitionalState(Instance.LifecycleState state) {
        return state == Instance.LifecycleState.Provisioning
                || state == Instance.LifecycleState.Starting
                || state == Instance.LifecycleState.Stopping
                || state == Instance.LifecycleState.Moving;
    }

    private static boolean isTransientNetworkError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof UnknownHostException
                    || current instanceof ConnectException
                    || current instanceof SocketTimeoutException) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("unknownhostexception")
                        || lower.contains("connectexception")
                        || lower.contains("timed out")
                        || lower.contains("connection reset")
                        || lower.contains("connection refused")) {
                    return true;
                }
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current != null && !(current instanceof BmcException) && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current != null ? current : error;
    }

    private InstanceDetails resolveLocalInstance(BootInstance task) {
        try {
            if (task.getTargetInstanceDetailId() != null) {
                Optional<InstanceDetails> byId = instanceDetailRepository.findById(task.getTargetInstanceDetailId());
                if (byId.isPresent()) {
                    return byId.get();
                }
            }
            if (StringUtils.isNotBlank(task.getTargetInstanceId())) {
                return instanceDetailRepository.findByInstanceId(task.getTargetInstanceId().trim());
            }
        } catch (Exception e) {
            log.debug("查询本地实例记录失败: {}", e.getMessage());
        }
        return null;
    }

    private void syncLocalInstance(
            InstanceDetails localDetail,
            Instance remote,
            Integer ocpus,
            Integer memoryGb,
            String state) {
        if (localDetail == null) {
            return;
        }
        try {
            if (ocpus != null && ocpus > 0) {
                localDetail.setOcpus(ocpus);
            }
            if (memoryGb != null && memoryGb > 0) {
                localDetail.setMemoryInGBs(memoryGb);
            }
            if (StringUtils.isNotBlank(state)) {
                localDetail.setState(state);
            }
            if (remote != null && StringUtils.isNotBlank(remote.getDisplayName())) {
                localDetail.setDisplayName(remote.getDisplayName());
            }
            instanceDetailRepository.saveAndFlush(localDetail);
        } catch (Exception e) {
            log.warn("同步本地实例状态失败 instanceDetailId={}: {}", localDetail.getId(), e.getMessage());
        }
    }

    private static void closeQuietly(Compute compute) {
        if (compute != null) {
            try {
                compute.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }
}
