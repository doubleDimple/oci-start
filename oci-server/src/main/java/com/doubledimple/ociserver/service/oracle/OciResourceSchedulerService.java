package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.responses.ListInstancesResponse;
import com.oracle.bmc.resourcescheduler.Schedule;
import com.oracle.bmc.resourcescheduler.ScheduleClient;
import com.oracle.bmc.resourcescheduler.model.CreateScheduleDetails;
import com.oracle.bmc.resourcescheduler.model.Resource;
import com.oracle.bmc.resourcescheduler.model.ScheduleSummary;
import com.oracle.bmc.resourcescheduler.requests.ActivateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.CreateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.DeactivateScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.DeleteScheduleRequest;
import com.oracle.bmc.resourcescheduler.requests.ListSchedulesRequest;
import com.oracle.bmc.resourcescheduler.responses.CreateScheduleResponse;
import com.oracle.bmc.resourcescheduler.responses.ListSchedulesResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Function;

/**
 * OCI Resource Scheduler 云端原生定时任务服务：
 * - 托管在 Oracle 云端定时启停/备份计算实例，无需本地面板或 Cron 进程常驻
 * - 支持 CRON / iCal 周期计划创建、激活、暂停与删除
 * - 自动拉取当前区域计算实例列表供前端快捷勾选目标资源 OCID
 */
@Slf4j
@Service
public class OciResourceSchedulerService {

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Schedule> scheduleClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory;

    @Autowired
    public OciResourceSchedulerService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> ScheduleClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> ComputeClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciResourceSchedulerService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Schedule> scheduleClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.scheduleClientFactory = scheduleClientFactory;
        this.computeClientFactory = computeClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        Schedule scheduleClient = null;
        Compute computeClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            scheduleClient = scheduleClientFactory.apply(provider);
            computeClient = computeClientFactory.apply(provider);

            List<String> warnings = new ArrayList<>();
            List<ScheduleSummary> rawSchedules = listAllSchedules(scheduleClient, tenancyId);

            List<Map<String, Object>> schedules = new ArrayList<>();
            int activeCount = 0;
            int inactiveCount = 0;
            int startActionCount = 0;
            int stopActionCount = 0;

            for (ScheduleSummary item : rawSchedules) {
                String state = item.getLifecycleState() != null
                        ? item.getLifecycleState().getValue() : "UNKNOWN";
                if ("DELETED".equalsIgnoreCase(state)) {
                    continue;
                }
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    activeCount++;
                } else if ("INACTIVE".equalsIgnoreCase(state)) {
                    inactiveCount++;
                }
                String action = item.getAction() != null ? item.getAction().getValue() : "UNKNOWN";
                if ("START_RESOURCE".equalsIgnoreCase(action)) {
                    startActionCount++;
                } else if ("STOP_RESOURCE".equalsIgnoreCase(action)) {
                    stopActionCount++;
                }
                schedules.add(mapScheduleSummary(item));
            }

            List<Map<String, Object>> candidateInstances = new ArrayList<>();
            try {
                candidateInstances = listCandidateInstances(computeClient, tenancyId);
            } catch (Exception e) {
                log.warn("加载定时任务可选实例列表失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("加载当前区域计算实例列表失败，仍可手动输入资源 OCID：" + e.getMessage());
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("tenantName", tenant.getUserName());
            result.put("region", tenant.getRegion());
            result.put("totalCount", schedules.size());
            result.put("activeCount", activeCount);
            result.put("inactiveCount", inactiveCount);
            result.put("startActionCount", startActionCount);
            result.put("stopActionCount", stopActionCount);
            result.put("schedules", schedules);
            result.put("candidateInstances", candidateInstances);
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(computeClient);
            closeQuietly(scheduleClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> createSchedule(
            Long tenantId,
            String displayName,
            String description,
            String action,
            String recurrenceType,
            String recurrenceDetails,
            List<String> resourceIds,
            String localTimeZone) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String trimmedName = StringUtils.trimToNull(displayName);
        if (trimmedName == null) {
            throw new IllegalArgumentException("计划名称不能为空");
        }
        CreateScheduleDetails.Action parsedAction = parseCreateAction(action);
        CreateScheduleDetails.RecurrenceType parsedRecurrenceType = parseRecurrenceType(recurrenceType);
        String trimmedRecurrence = StringUtils.trimToNull(recurrenceDetails);
        if (trimmedRecurrence == null) {
            throw new IllegalArgumentException("调度周期表达式（CRON / iCal）不能为空");
        }
        if (parsedRecurrenceType == CreateScheduleDetails.RecurrenceType.Cron) {
            validateBasicCron(trimmedRecurrence);
        }

        List<Resource> resources = buildResourceList(resourceIds);
        if (resources.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个目标资源 OCID");
        }

        String resolvedTz = StringUtils.trimToNull(localTimeZone);
        if (resolvedTz == null) {
            resolvedTz = "UTC";
        }

        TenantProxyBinder.applyForTenant(tenant);
        Schedule client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = scheduleClientFactory.apply(provider);

            CreateScheduleDetails.Builder detailsBuilder = CreateScheduleDetails.builder()
                    .compartmentId(tenancyId)
                    .displayName(trimmedName)
                    .action(parsedAction)
                    .recurrenceType(parsedRecurrenceType)
                    .recurrenceDetails(trimmedRecurrence)
                    .resources(resources)
                    .localTimeZone(resolvedTz);
            if (StringUtils.isNotBlank(description)) {
                detailsBuilder.description(description.trim());
            }

            CreateScheduleResponse resp = client.createSchedule(
                    CreateScheduleRequest.builder()
                            .createScheduleDetails(detailsBuilder.build())
                            .build());
            com.oracle.bmc.resourcescheduler.model.Schedule created = resp != null ? resp.getSchedule() : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created != null ? created.getId() : null);
            out.put("displayName", created != null ? created.getDisplayName() : trimmedName);
            out.put("action", parsedAction.getValue());
            out.put("recurrenceType", parsedRecurrenceType.getValue());
            out.put("recurrenceDetails", trimmedRecurrence);
            out.put("localTimeZone", resolvedTz);
            out.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "CREATING");
            out.put("workRequestId", resp != null ? resp.getOpcWorkRequestId() : null);
            return out;
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    public void activateSchedule(Long tenantId, String scheduleId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String trimmedId = requireScheduleId(scheduleId);
        withScheduleClient(tenant, client -> {
            client.activateSchedule(ActivateScheduleRequest.builder().scheduleId(trimmedId).build());
            return null;
        });
    }

    public void deactivateSchedule(Long tenantId, String scheduleId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String trimmedId = requireScheduleId(scheduleId);
        withScheduleClient(tenant, client -> {
            client.deactivateSchedule(DeactivateScheduleRequest.builder().scheduleId(trimmedId).build());
            return null;
        });
    }

    public void deleteSchedule(Long tenantId, String scheduleId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String trimmedId = requireScheduleId(scheduleId);
        withScheduleClient(tenant, client -> {
            client.deleteSchedule(DeleteScheduleRequest.builder().scheduleId(trimmedId).build());
            return null;
        });
    }

    private List<ScheduleSummary> listAllSchedules(Schedule client, String tenancyId) {
        List<ScheduleSummary> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListSchedulesResponse resp = client.listSchedules(
                    ListSchedulesRequest.builder()
                            .compartmentId(tenancyId)
                            .limit(50)
                            .page(page)
                            .build());
            if (resp != null && resp.getScheduleCollection() != null
                    && resp.getScheduleCollection().getItems() != null) {
                all.addAll(resp.getScheduleCollection().getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
            guard++;
        } while (StringUtils.isNotBlank(page) && guard < 10);
        return all;
    }

    private List<Map<String, Object>> listCandidateInstances(Compute computeClient, String tenancyId) {
        List<Map<String, Object>> instances = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListInstancesResponse resp = computeClient.listInstances(
                    ListInstancesRequest.builder()
                            .compartmentId(tenancyId)
                            .limit(50)
                            .page(page)
                            .build());
            if (resp != null && resp.getItems() != null) {
                for (Instance inst : resp.getItems()) {
                    if (inst.getLifecycleState() == Instance.LifecycleState.Terminated
                            || inst.getLifecycleState() == Instance.LifecycleState.Terminating) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", inst.getId());
                    row.put("displayName", StringUtils.defaultString(inst.getDisplayName()));
                    row.put("shape", StringUtils.defaultString(inst.getShape()));
                    row.put("lifecycleState", inst.getLifecycleState() != null
                            ? inst.getLifecycleState().getValue() : "UNKNOWN");
                    instances.add(row);
                }
            }
            page = resp != null ? resp.getOpcNextPage() : null;
            guard++;
        } while (StringUtils.isNotBlank(page) && guard < 5);
        return instances;
    }

    private Map<String, Object> mapScheduleSummary(ScheduleSummary item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", item.getId());
        out.put("displayName", StringUtils.defaultString(item.getDisplayName()));
        out.put("description", StringUtils.defaultString(item.getDescription()));
        out.put("action", item.getAction() != null ? item.getAction().getValue() : "UNKNOWN");
        out.put("recurrenceType", item.getRecurrenceType() != null ? item.getRecurrenceType().getValue() : "CRON");
        out.put("recurrenceDetails", StringUtils.defaultString(item.getRecurrenceDetails()));
        out.put("localTimeZone", StringUtils.defaultIfBlank(item.getLocalTimeZone(), "UTC"));
        out.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "UNKNOWN");
        out.put("lastRunStatus", item.getLastRunStatus() != null ? item.getLastRunStatus().getValue() : null);
        out.put("timeLastRun", formatDate(item.getTimeLastRun()));
        out.put("timeNextRun", formatDate(item.getTimeNextRun()));
        out.put("timeCreated", formatDate(item.getTimeCreated()));

        List<String> resourceIds = new ArrayList<>();
        if (item.getResources() != null) {
            for (Resource r : item.getResources()) {
                if (r != null && StringUtils.isNotBlank(r.getId())) {
                    resourceIds.add(r.getId());
                }
            }
        }
        out.put("resourceIds", resourceIds);
        out.put("resourceCount", resourceIds.size());
        return out;
    }

    static CreateScheduleDetails.Action parseCreateAction(String action) {
        String normalized = StringUtils.trimToEmpty(action).toUpperCase(Locale.ROOT);
        if ("START_RESOURCE".equals(normalized) || "START".equals(normalized)) {
            return CreateScheduleDetails.Action.StartResource;
        }
        if ("STOP_RESOURCE".equals(normalized) || "STOP".equals(normalized)) {
            return CreateScheduleDetails.Action.StopResource;
        }
        if ("BACKUP_RESOURCE".equals(normalized) || "BACKUP".equals(normalized)) {
            return CreateScheduleDetails.Action.BackupResource;
        }
        throw new IllegalArgumentException("不支持的定时动作，仅支持 START_RESOURCE / STOP_RESOURCE / BACKUP_RESOURCE");
    }

    static CreateScheduleDetails.RecurrenceType parseRecurrenceType(String type) {
        String normalized = StringUtils.trimToEmpty(type).toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() || "CRON".equals(normalized)) {
            return CreateScheduleDetails.RecurrenceType.Cron;
        }
        if ("ICAL".equals(normalized)) {
            return CreateScheduleDetails.RecurrenceType.Ical;
        }
        throw new IllegalArgumentException("不支持的周期类型，仅支持 CRON 或 ICAL");
    }

    static void validateBasicCron(String cronExpr) {
        String[] fields = cronExpr.trim().split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException("OCI Resource Scheduler CRON 必须为 5 段格式（分 时 日 月 周），例如 0 0 * * *");
        }
    }

    private static List<Resource> buildResourceList(List<String> resourceIds) {
        if (resourceIds == null || resourceIds.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String id : resourceIds) {
            String trimmed = StringUtils.trimToNull(id);
            if (trimmed != null) {
                if (!trimmed.startsWith("ocid1.")) {
                    throw new IllegalArgumentException("无效的资源 OCID：" + trimmed);
                }
                dedup.add(trimmed);
            }
        }
        List<Resource> out = new ArrayList<>();
        for (String id : dedup) {
            out.add(Resource.builder().id(id).build());
        }
        return out;
    }

    private static String requireScheduleId(String scheduleId) {
        String trimmed = StringUtils.trimToNull(scheduleId);
        if (trimmed == null) {
            throw new IllegalArgumentException("scheduleId 不能为空");
        }
        return trimmed;
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) {
            throw new IllegalArgumentException("请先选择 OCI 租户");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("租户不存在: " + tenantId));
        OciPermissions.require(tenant, permission);
        return tenant;
    }

    private static String requireTenancyId(Tenant tenant) {
        String tenancyId = StringUtils.trimToNull(tenant.getTenancy());
        if (tenancyId == null) {
            throw new IllegalStateException("租户未配置 Tenancy OCID");
        }
        return tenancyId;
    }

    private <T> T withScheduleClient(Tenant tenant, Function<Schedule, T> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Schedule client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = scheduleClientFactory.apply(provider);
            return action.apply(client);
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static String formatDate(Date date) {
        if (date == null) return null;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(date);
    }
}
