package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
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
import com.oracle.bmc.monitoring.Monitoring;
import com.oracle.bmc.monitoring.MonitoringClient;
import com.oracle.bmc.monitoring.model.AggregatedDatapoint;
import com.oracle.bmc.monitoring.model.Alarm;
import com.oracle.bmc.monitoring.model.AlarmHistoryCollection;
import com.oracle.bmc.monitoring.model.AlarmHistoryEntry;
import com.oracle.bmc.monitoring.model.AlarmStatusSummary;
import com.oracle.bmc.monitoring.model.AlarmSummary;
import com.oracle.bmc.monitoring.model.CreateAlarmDetails;
import com.oracle.bmc.monitoring.model.MetricData;
import com.oracle.bmc.monitoring.model.SummarizeMetricsDataDetails;
import com.oracle.bmc.monitoring.model.Suppression;
import com.oracle.bmc.monitoring.model.UpdateAlarmDetails;
import com.oracle.bmc.monitoring.requests.CreateAlarmRequest;
import com.oracle.bmc.monitoring.requests.DeleteAlarmRequest;
import com.oracle.bmc.monitoring.requests.GetAlarmHistoryRequest;
import com.oracle.bmc.monitoring.requests.ListAlarmsRequest;
import com.oracle.bmc.monitoring.requests.ListAlarmsStatusRequest;
import com.oracle.bmc.monitoring.requests.RemoveAlarmSuppressionRequest;
import com.oracle.bmc.monitoring.requests.SummarizeMetricsDataRequest;
import com.oracle.bmc.monitoring.requests.UpdateAlarmRequest;
import com.oracle.bmc.monitoring.responses.CreateAlarmResponse;
import com.oracle.bmc.monitoring.responses.GetAlarmHistoryResponse;
import com.oracle.bmc.monitoring.responses.ListAlarmsResponse;
import com.oracle.bmc.monitoring.responses.ListAlarmsStatusResponse;
import com.oracle.bmc.monitoring.responses.SummarizeMetricsDataResponse;
import com.oracle.bmc.monitoring.responses.UpdateAlarmResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI 原生云监控与告警 (Monitoring & Alarms) 服务（Always Free 5 亿数据点摄入 + 10 亿数据点检索/月）：
 * - 免探针直接查询 OCI Telemetry 原生计算/网络/磁盘指标趋势 (SummarizeMetricsData)
 * - 查看告警规则与实时触发状态 (FIRING / OK / SUSPENDED)、触发历史时间线
 * - 创建告警、启停告警、一键静默/解除静默、删除告警
 */
@Slf4j
@Service
public class OciMonitoringService {

    private static final Set<String> ALLOWED_STATISTICS = new HashSet<>(Arrays.asList("mean", "max", "min", "sum", "p90", "p95", "p99"));
    private static final Set<String> ALLOWED_INTERVALS = new HashSet<>(Arrays.asList("1m", "5m", "15m", "1h"));
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.-]{1,120}$");
    private static final Pattern SAFE_RESOURCE_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,200}$");

    private final TenantRepository tenantRepository;
    private final OracleInstanceDetailRepository instanceDetailRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Monitoring> monitoringClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory;
    private final BiFunction<Tenant, String, List<String>> compartmentIdsResolver;

    @Autowired
    public OciMonitoringService(
            TenantRepository tenantRepository,
            OracleInstanceDetailRepository instanceDetailRepository) {
        this(
                tenantRepository,
                instanceDetailRepository,
                OciUtils::getProvider,
                provider -> MonitoringClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> ComputeClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                null
        );
    }

    OciMonitoringService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Monitoring> monitoringClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory) {
        this(
                tenantRepository,
                null,
                providerFactory,
                monitoringClientFactory,
                computeClientFactory,
                (tenant, rootId) -> Collections.singletonList(rootId)
        );
    }

    OciMonitoringService(
            TenantRepository tenantRepository,
            OracleInstanceDetailRepository instanceDetailRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Monitoring> monitoringClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory,
            BiFunction<Tenant, String, List<String>> compartmentIdsResolver) {
        this.tenantRepository = tenantRepository;
        this.instanceDetailRepository = instanceDetailRepository;
        this.providerFactory = providerFactory;
        this.monitoringClientFactory = monitoringClientFactory;
        this.computeClientFactory = computeClientFactory;
        this.compartmentIdsResolver = compartmentIdsResolver != null
                ? compartmentIdsResolver
                : this::defaultResolveCompartmentIds;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String compartmentId = requireCompartmentId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        Monitoring monitoringClient = null;
        Compute computeClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            monitoringClient = monitoringClientFactory.apply(provider);
            computeClient = computeClientFactory.apply(provider);

            List<AlarmSummary> rawAlarms = new ArrayList<>();
            try {
                ListAlarmsResponse alarmsResp = monitoringClient.listAlarms(ListAlarmsRequest.builder()
                        .compartmentId(compartmentId)
                        .compartmentIdInSubtree(true)
                        .limit(100)
                        .build());
                if (alarmsResp != null && alarmsResp.getItems() != null) {
                    rawAlarms.addAll(alarmsResp.getItems());
                }
            } catch (Exception e) {
                log.warn("查询告警列表失败 tenantId={}: {}", tenantId, e.getMessage());
            }

            Map<String, AlarmStatusSummary> statusById = new HashMap<>();
            try {
                ListAlarmsStatusResponse statusResp = monitoringClient.listAlarmsStatus(ListAlarmsStatusRequest.builder()
                        .compartmentId(compartmentId)
                        .compartmentIdInSubtree(true)
                        .limit(100)
                        .build());
                if (statusResp != null && statusResp.getItems() != null) {
                    for (AlarmStatusSummary st : statusResp.getItems()) {
                        statusById.put(st.getId(), st);
                    }
                }
            } catch (Exception e) {
                log.debug("查询告警状态失败 tenantId={}: {}", tenantId, e.getMessage());
            }

            long now = System.currentTimeMillis();
            int firingCount = 0;
            int okCount = 0;
            int disabledCount = 0;
            int suppressedCount = 0;

            List<Map<String, Object>> alarms = new ArrayList<>(rawAlarms.size());
            for (AlarmSummary alarm : rawAlarms) {
                if (alarm.getLifecycleState() == Alarm.LifecycleState.Deleted) {
                    continue;
                }
                AlarmStatusSummary st = statusById.get(alarm.getId());
                boolean enabled = Boolean.TRUE.equals(alarm.getIsEnabled());
                Suppression sup = alarm.getSuppression();
                boolean suppressed = sup != null
                        && sup.getTimeSuppressFrom() != null
                        && sup.getTimeSuppressUntil() != null
                        && sup.getTimeSuppressFrom().getTime() <= now
                        && sup.getTimeSuppressUntil().getTime() > now;

                String liveStatus = st != null && st.getStatus() != null
                        ? st.getStatus().getValue()
                        : (enabled ? "OK" : "DISABLED");
                if (!enabled) {
                    disabledCount++;
                } else if (suppressed || "SUSPENDED".equalsIgnoreCase(liveStatus)) {
                    suppressedCount++;
                } else if ("FIRING".equalsIgnoreCase(liveStatus)) {
                    firingCount++;
                } else {
                    okCount++;
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", alarm.getId());
                row.put("displayName", alarm.getDisplayName());
                row.put("compartmentId", alarm.getCompartmentId());
                row.put("namespace", alarm.getNamespace());
                row.put("query", alarm.getQuery());
                row.put("severity", alarm.getSeverity() != null ? alarm.getSeverity().getValue() : "WARNING");
                row.put("isEnabled", enabled);
                row.put("lifecycleState", alarm.getLifecycleState() != null ? alarm.getLifecycleState().getValue() : null);
                row.put("status", liveStatus);
                row.put("timestampTriggered", st != null ? formatDate(st.getTimestampTriggered()) : null);
                row.put("alarmSummary", st != null ? st.getAlarmSummary() : null);
                row.put("destinations", alarm.getDestinations() != null ? alarm.getDestinations() : Collections.emptyList());
                row.put("suppressed", suppressed);
                if (sup != null) {
                    row.put("suppressFrom", formatDate(sup.getTimeSuppressFrom()));
                    row.put("suppressUntil", formatDate(sup.getTimeSuppressUntil()));
                    row.put("suppressDescription", sup.getDescription());
                }
                alarms.add(row);
            }

            List<String> compartmentIds = compartmentIdsResolver.apply(tenant, compartmentId);
            List<Map<String, Object>> instances = loadInstances(tenant, computeClient, compartmentIds);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalAlarms", alarms.size());
            summary.put("firingCount", firingCount);
            summary.put("okCount", okCount);
            summary.put("disabledCount", disabledCount);
            summary.put("suppressedCount", suppressedCount);
            summary.put("instanceCount", instances.size());
            summary.put("compartmentCount", compartmentIds.size());

            log.info("云监控总览查询完成 tenantId={}, region={}, compartments={}, instances={}, alarms={}",
                    tenantId, tenant.getRegion(), compartmentIds.size(), instances.size(), alarms.size());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", compartmentId);
            result.put("region", tenant.getRegion());
            result.put("summary", summary);
            result.put("alarms", alarms);
            result.put("instances", instances);
            return result;
        } finally {
            closeQuietly(computeClient);
            closeQuietly(monitoringClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> queryMetrics(
            Long tenantId,
            String namespace,
            String metricName,
            String statistic,
            String interval,
            String resourceId,
            Integer hours,
            String customQuery) {
        return queryMetrics(tenantId, namespace, metricName, statistic, interval, resourceId, hours, customQuery, null);
    }

    public Map<String, Object> queryMetrics(
            Long tenantId,
            String namespace,
            String metricName,
            String statistic,
            String interval,
            String resourceId,
            Integer hours,
            String customQuery,
            String explicitCompartmentId) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        final String rootCompartmentId = requireCompartmentId(tenant);
        final String ns = StringUtils.defaultIfBlank(StringUtils.trimToNull(namespace), "oci_computeagent");
        if (!SAFE_IDENTIFIER.matcher(ns).matches()) {
            throw new IllegalArgumentException("无效的指标命名空间: " + ns);
        }

        final int rangeHours = hours != null ? Math.max(1, Math.min(168, hours)) : 6;
        String rawInterval = StringUtils.trimToEmpty(interval);
        final String resolvedInterval = ALLOWED_INTERVALS.contains(rawInterval)
                ? rawInterval
                : (rangeHours <= 3 ? "1m" : (rangeHours <= 24 ? "5m" : "15m"));

        final String rid = StringUtils.trimToNull(resourceId);
        if (rid != null && !SAFE_RESOURCE_ID.matcher(rid).matches()) {
            throw new IllegalArgumentException("无效的资源 OCID");
        }

        // Build MQL queries (multiple when filtering oci_vcn by an instance OCID with multiple VNICs)
        final List<String> queries = new ArrayList<>();
        final String displayQuery;
        if (StringUtils.isNotBlank(customQuery)) {
            displayQuery = customQuery.trim();
            queries.add(displayQuery);
        } else {
            String metric = requireText(metricName, "指标名称不能为空");
            if (!SAFE_IDENTIFIER.matcher(metric).matches()) {
                throw new IllegalArgumentException("无效的指标名称: " + metric);
            }
            String stat = StringUtils.defaultIfBlank(StringUtils.trimToNull(statistic), "mean").toLowerCase(Locale.ROOT);
            if (!ALLOWED_STATISTICS.contains(stat)) {
                throw new IllegalArgumentException("不支持的聚合函数: " + stat);
            }
            if (rid != null && "oci_vcn".equals(ns) && rid.startsWith("ocid1.instance.")) {
                List<String> vnicIds = resolveInstanceVnicIds(rid);
                if (!vnicIds.isEmpty()) {
                    for (String vid : vnicIds) {
                        queries.add(metric + "[" + resolvedInterval + "]{resourceId = \"" + vid + "\"}." + stat + "()");
                    }
                    displayQuery = queries.get(0);
                } else {
                    displayQuery = metric + "[" + resolvedInterval + "]." + stat + "()";
                    queries.add(displayQuery);
                }
            } else if (rid != null) {
                displayQuery = metric + "[" + resolvedInterval + "]{resourceId = \"" + rid + "\"}." + stat + "()";
                queries.add(displayQuery);
            } else {
                displayQuery = metric + "[" + resolvedInterval + "]." + stat + "()";
                queries.add(displayQuery);
            }
        }

        final Date endTime = new Date();
        final Date startTime = new Date(endTime.getTime() - rangeHours * 3600_000L);
        final String resolvedExplicitCompartment = resolveTargetCompartmentId(explicitCompartmentId, rid);
        final Map<String, String> vnicToInstanceName = "oci_vcn".equals(ns)
                ? buildVnicInstanceNameMap(tenantId)
                : Collections.emptyMap();

        return withMonitoring(tenant, client -> {
            List<MetricData> items = new ArrayList<>();
            int compartmentsTried = 0;

            if (StringUtils.isNotBlank(resolvedExplicitCompartment)) {
                boolean isRoot = resolvedExplicitCompartment.equals(rootCompartmentId);
                compartmentsTried++;
                items.addAll(executeMetricQueries(client, resolvedExplicitCompartment, isRoot, ns, queries, startTime, endTime));
                // If explicit sub-compartment had no data, try root with subtree as safety net
                if (items.isEmpty() && !isRoot) {
                    compartmentsTried++;
                    items.addAll(executeMetricQueries(client, rootCompartmentId, true, ns, queries, startTime, endTime));
                }
            } else {
                compartmentsTried++;
                items.addAll(executeMetricQueries(client, rootCompartmentId, true, ns, queries, startTime, endTime));
                // Fallback: if root+subtree returned empty, query each sub-compartment directly
                if (items.isEmpty()) {
                    List<String> allCompartments = compartmentIdsResolver.apply(tenant, rootCompartmentId);
                    for (String cid : allCompartments) {
                        if (StringUtils.isBlank(cid) || cid.equals(rootCompartmentId)) {
                            continue;
                        }
                        compartmentsTried++;
                        try {
                            items.addAll(executeMetricQueries(client, cid, false, ns, queries, startTime, endTime));
                        } catch (Exception ex) {
                            log.debug("子区间指标查询跳过 compartment={}: {}", cid, ex.getMessage());
                        }
                    }
                }
            }

            List<Map<String, Object>> series = new ArrayList<>();
            for (MetricData data : items) {
                Map<String, String> dims = data.getDimensions() != null ? data.getDimensions() : Collections.emptyMap();
                String resId = dims.get("resourceId");
                String label = StringUtils.defaultIfBlank(
                        dims.get("resourceDisplayName"),
                        resId != null && vnicToInstanceName.containsKey(resId)
                                ? vnicToInstanceName.get(resId)
                                : StringUtils.defaultIfBlank(resId, data.getName())
                );
                String unit = data.getMetadata() != null ? data.getMetadata().get("unit") : null;

                List<AggregatedDatapoint> rawPoints = data.getAggregatedDatapoints() != null
                        ? new ArrayList<>(data.getAggregatedDatapoints())
                        : Collections.emptyList();
                rawPoints.sort(Comparator.comparing(AggregatedDatapoint::getTimestamp, Comparator.nullsLast(Comparator.naturalOrder())));

                List<Map<String, Object>> points = new ArrayList<>(rawPoints.size());
                double sum = 0.0;
                double max = Double.NEGATIVE_INFINITY;
                Double latest = null;
                int count = 0;
                for (AggregatedDatapoint pt : rawPoints) {
                    if (pt.getTimestamp() == null || pt.getValue() == null) {
                        continue;
                    }
                    double v = pt.getValue();
                    sum += v;
                    if (v > max) {
                        max = v;
                    }
                    latest = v;
                    count++;
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("timestamp", formatDate(pt.getTimestamp()));
                    p.put("value", Math.round(v * 100.0) / 100.0);
                    points.add(p);
                }

                Map<String, Object> s = new LinkedHashMap<>();
                s.put("name", data.getName());
                s.put("label", label);
                s.put("resourceId", resId);
                s.put("unit", unit);
                s.put("dimensions", dims);
                s.put("latest", latest != null ? Math.round(latest * 100.0) / 100.0 : null);
                s.put("avg", count > 0 ? Math.round((sum / count) * 100.0) / 100.0 : null);
                s.put("max", count > 0 ? Math.round(max * 100.0) / 100.0 : null);
                s.put("points", points);
                series.add(s);
            }

            log.info("云监控指标查询完成 tenantId={}, region={}, ns={}, mql={}, compartmentsTried={}, seriesCount={}",
                    tenantId, tenant.getRegion(), ns, displayQuery, compartmentsTried, series.size());

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("namespace", ns);
            out.put("query", displayQuery);
            out.put("interval", resolvedInterval);
            out.put("hours", rangeHours);
            out.put("startTime", formatDate(startTime));
            out.put("endTime", formatDate(endTime));
            out.put("series", series);
            return out;
        });
    }

    public Map<String, Object> createAlarm(
            Long tenantId,
            String displayName,
            String namespace,
            String query,
            String severity,
            String pendingDuration,
            String body,
            List<String> destinations,
            Boolean isEnabled) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String compartmentId = requireCompartmentId(tenant);
        String name = requireText(displayName, "告警名称不能为空");
        String ns = StringUtils.defaultIfBlank(StringUtils.trimToNull(namespace), "oci_computeagent");
        String mql = requireText(query, "MQL 查询表达式不能为空");
        if (destinations == null || destinations.isEmpty()) {
            throw new IllegalArgumentException("请至少填写一个通知主题 (ONS Topic OCID) 作为告警接收目标");
        }
        List<String> cleanDestinations = new ArrayList<>();
        for (String dest : destinations) {
            if (StringUtils.isNotBlank(dest)) {
                cleanDestinations.add(dest.trim());
            }
        }
        if (cleanDestinations.isEmpty()) {
            throw new IllegalArgumentException("请至少填写一个有效的通知主题 OCID");
        }

        CreateAlarmDetails details = CreateAlarmDetails.builder()
                .compartmentId(compartmentId)
                .metricCompartmentId(compartmentId)
                .metricCompartmentIdInSubtree(true)
                .displayName(name)
                .namespace(ns)
                .query(mql)
                .severity(parseSeverity(severity))
                .pendingDuration(StringUtils.defaultIfBlank(StringUtils.trimToNull(pendingDuration), "PT5M"))
                .body(StringUtils.trimToNull(body))
                .destinations(cleanDestinations)
                .isEnabled(isEnabled == null || isEnabled)
                .build();

        return withMonitoring(tenant, client -> {
            CreateAlarmResponse resp = client.createAlarm(CreateAlarmRequest.builder()
                    .createAlarmDetails(details)
                    .build());
            Alarm created = resp.getAlarm();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created.getId());
            out.put("displayName", created.getDisplayName());
            out.put("severity", created.getSeverity() != null ? created.getSeverity().getValue() : null);
            out.put("isEnabled", created.getIsEnabled());
            return out;
        });
    }

    public Map<String, Object> toggleAlarm(Long tenantId, String alarmId, Boolean isEnabled) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String id = requireText(alarmId, "告警 ID 不能为空");
        if (isEnabled == null) {
            throw new IllegalArgumentException("isEnabled 不能为空");
        }
        return withMonitoring(tenant, client -> {
            UpdateAlarmResponse resp = client.updateAlarm(UpdateAlarmRequest.builder()
                    .alarmId(id)
                    .updateAlarmDetails(UpdateAlarmDetails.builder()
                            .isEnabled(isEnabled)
                            .build())
                    .build());
            Alarm updated = resp.getAlarm();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", updated.getId());
            out.put("isEnabled", updated.getIsEnabled());
            return out;
        });
    }

    public Map<String, Object> suppressAlarm(Long tenantId, String alarmId, Integer durationMinutes, String description) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String id = requireText(alarmId, "告警 ID 不能为空");
        int mins = durationMinutes != null ? Math.max(5, Math.min(43200, durationMinutes)) : 60;
        Date from = new Date();
        Date until = new Date(from.getTime() + mins * 60_000L);
        Suppression suppression = Suppression.builder()
                .description(StringUtils.defaultIfBlank(StringUtils.trimToNull(description), "Muted via console"))
                .timeSuppressFrom(from)
                .timeSuppressUntil(until)
                .build();

        return withMonitoring(tenant, client -> {
            client.updateAlarm(UpdateAlarmRequest.builder()
                    .alarmId(id)
                    .updateAlarmDetails(UpdateAlarmDetails.builder()
                            .suppression(suppression)
                            .build())
                    .build());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("suppressFrom", formatDate(from));
            out.put("suppressUntil", formatDate(until));
            return out;
        });
    }

    public void removeSuppression(Long tenantId, String alarmId) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String id = requireText(alarmId, "告警 ID 不能为空");
        withMonitoring(tenant, client -> {
            client.removeAlarmSuppression(RemoveAlarmSuppressionRequest.builder()
                    .alarmId(id)
                    .build());
            return null;
        });
    }

    public Map<String, Object> getAlarmHistory(Long tenantId, String alarmId) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String id = requireText(alarmId, "告警 ID 不能为空");
        return withMonitoring(tenant, client -> {
            GetAlarmHistoryResponse resp = client.getAlarmHistory(GetAlarmHistoryRequest.builder()
                    .alarmId(id)
                    .alarmHistorytype(GetAlarmHistoryRequest.AlarmHistorytype.StateHistory)
                    .limit(50)
                    .build());
            AlarmHistoryCollection col = resp != null ? resp.getAlarmHistoryCollection() : null;
            List<Map<String, Object>> entries = new ArrayList<>();
            if (col != null && col.getEntries() != null) {
                for (AlarmHistoryEntry entry : col.getEntries()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("summary", entry.getSummary());
                    item.put("alarmSummary", entry.getAlarmSummary());
                    item.put("timestamp", formatDate(entry.getTimestamp()));
                    item.put("timestampTriggered", formatDate(entry.getTimestampTriggered()));
                    entries.add(item);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("alarmId", id);
            out.put("isEnabled", col != null && Boolean.TRUE.equals(col.getIsEnabled()));
            out.put("entries", entries);
            return out;
        });
    }

    public void deleteAlarm(Long tenantId, String alarmId) {
        Tenant tenant = requireTenant(tenantId, "TRAFFIC_READ");
        String id = requireText(alarmId, "告警 ID 不能为空");
        withMonitoring(tenant, client -> {
            client.deleteAlarm(DeleteAlarmRequest.builder().alarmId(id).build());
            return null;
        });
    }

    private List<MetricData> executeMetricQueries(
            Monitoring client,
            String compartmentId,
            boolean subtree,
            String namespace,
            List<String> queries,
            Date startTime,
            Date endTime) {
        List<MetricData> collected = new ArrayList<>();
        for (String mql : queries) {
            SummarizeMetricsDataResponse resp = client.summarizeMetricsData(SummarizeMetricsDataRequest.builder()
                    .compartmentId(compartmentId)
                    .compartmentIdInSubtree(subtree)
                    .summarizeMetricsDataDetails(SummarizeMetricsDataDetails.builder()
                            .namespace(namespace)
                            .query(mql)
                            .startTime(startTime)
                            .endTime(endTime)
                            .build())
                    .build());
            if (resp != null && resp.getItems() != null) {
                collected.addAll(resp.getItems());
            }
        }
        return collected;
    }

    private List<Map<String, Object>> loadInstances(Tenant tenant, Compute computeClient, List<String> compartmentIds) {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (String cid : compartmentIds) {
            if (StringUtils.isBlank(cid)) {
                continue;
            }
            try {
                List<Instance> items = computeClient.listInstances(ListInstancesRequest.builder()
                        .compartmentId(cid)
                        .limit(100)
                        .build()).getItems();
                if (items != null) {
                    for (Instance ins : items) {
                        if (ins == null || ins.getId() == null || !seenIds.add(ins.getId())) {
                            continue;
                        }
                        if (ins.getLifecycleState() == Instance.LifecycleState.Terminated) {
                            continue;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", ins.getId());
                        row.put("displayName", StringUtils.defaultIfBlank(ins.getDisplayName(), ins.getId()));
                        row.put("shape", ins.getShape());
                        row.put("state", ins.getLifecycleState() != null ? ins.getLifecycleState().getValue() : null);
                        row.put("compartmentId", StringUtils.defaultIfBlank(ins.getCompartmentId(), cid));
                        boolean monitoringDisabled = ins.getAgentConfig() != null
                                && Boolean.TRUE.equals(ins.getAgentConfig().getIsMonitoringDisabled());
                        row.put("monitoringDisabled", monitoringDisabled);
                        list.add(row);
                    }
                }
            } catch (Exception e) {
                log.warn("云监控查询计算实例失败 tenantId={}, compartmentId={}: {}", tenant.getId(), cid, e.getMessage());
            }
        }
        // Fallback to locally synced instances if live compute query returned empty
        if (list.isEmpty() && instanceDetailRepository != null && tenant.getId() != null) {
            try {
                List<InstanceDetails> localItems = instanceDetailRepository.findByTenantId(tenant.getId());
                if (localItems != null) {
                    for (InstanceDetails local : localItems) {
                        if (local == null || StringUtils.isBlank(local.getInstanceId()) || !seenIds.add(local.getInstanceId())) {
                            continue;
                        }
                        if ("TERMINATED".equalsIgnoreCase(local.getState())) {
                            continue;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", local.getInstanceId());
                        row.put("displayName", StringUtils.defaultIfBlank(local.getDisplayName(), local.getInstanceId()));
                        row.put("shape", local.getShape());
                        row.put("state", local.getState());
                        row.put("compartmentId", StringUtils.defaultIfBlank(local.getCompartmentId(), tenant.getTenancy()));
                        row.put("monitoringDisabled", false);
                        list.add(row);
                    }
                }
            } catch (Exception e) {
                log.debug("读取本地实例缓存兜底失败 tenantId={}: {}", tenant.getId(), e.getMessage());
            }
        }
        return list;
    }

    private List<String> defaultResolveCompartmentIds(Tenant tenant, String rootCompartmentId) {
        Set<String> ids = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(rootCompartmentId)) {
            ids.add(rootCompartmentId);
        }
        try {
            List<String> remote = OciUtils.getAllCompartmentIds(tenant);
            if (remote != null) {
                for (String cid : remote) {
                    if (StringUtils.isNotBlank(cid)) {
                        ids.add(cid.trim());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("获取全部子区间失败 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        if (instanceDetailRepository != null && tenant.getId() != null) {
            try {
                List<InstanceDetails> locals = instanceDetailRepository.findByTenantId(tenant.getId());
                if (locals != null) {
                    for (InstanceDetails ins : locals) {
                        if (ins != null && StringUtils.isNotBlank(ins.getCompartmentId())) {
                            ids.add(ins.getCompartmentId().trim());
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取本地实例区间失败 tenantId={}: {}", tenant.getId(), e.getMessage());
            }
        }
        return new ArrayList<>(ids);
    }

    private String resolveTargetCompartmentId(String explicitCompartmentId, String resourceId) {
        String explicit = StringUtils.trimToNull(explicitCompartmentId);
        if (explicit != null) {
            return explicit;
        }
        if (StringUtils.isNotBlank(resourceId) && instanceDetailRepository != null) {
            try {
                InstanceDetails local = instanceDetailRepository.findByInstanceId(resourceId);
                if (local != null && StringUtils.isNotBlank(local.getCompartmentId())) {
                    return local.getCompartmentId().trim();
                }
            } catch (Exception e) {
                log.debug("按实例反查区间失败 resourceId={}: {}", resourceId, e.getMessage());
            }
        }
        return null;
    }

    private List<String> resolveInstanceVnicIds(String instanceId) {
        if (instanceDetailRepository == null || StringUtils.isBlank(instanceId)) {
            return Collections.emptyList();
        }
        try {
            InstanceDetails local = instanceDetailRepository.findByInstanceId(instanceId);
            if (local == null || StringUtils.isBlank(local.getVnicIds())) {
                return Collections.emptyList();
            }
            List<String> result = new ArrayList<>();
            for (String part : local.getVnicIds().split("[,;\\s]+")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && SAFE_RESOURCE_ID.matcher(trimmed).matches()) {
                    result.add(trimmed);
                }
            }
            return result;
        } catch (Exception e) {
            log.debug("解析实例 VNIC 失败 instanceId={}: {}", instanceId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, String> buildVnicInstanceNameMap(Long tenantId) {
        if (instanceDetailRepository == null || tenantId == null) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new HashMap<>();
        try {
            List<InstanceDetails> locals = instanceDetailRepository.findByTenantId(tenantId);
            if (locals != null) {
                for (InstanceDetails ins : locals) {
                    if (ins == null || StringUtils.isBlank(ins.getVnicIds())) {
                        continue;
                    }
                    String name = StringUtils.defaultIfBlank(ins.getDisplayName(), ins.getInstanceId());
                    for (String part : ins.getVnicIds().split("[,;\\s]+")) {
                        String vid = part.trim();
                        if (!vid.isEmpty()) {
                            map.put(vid, name);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("构建 VNIC 名称映射失败 tenantId={}: {}", tenantId, e.getMessage());
        }
        return map;
    }

    private static Alarm.Severity parseSeverity(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty()) {
            return Alarm.Severity.Warning;
        }
        for (Alarm.Severity s : Alarm.Severity.values()) {
            if (s.getValue().equalsIgnoreCase(val) || s.name().equalsIgnoreCase(val)) {
                return s;
            }
        }
        throw new IllegalArgumentException("不支持的告警级别: " + raw);
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) {
            throw new IllegalArgumentException("tenantId 不能为空");
        }
        Tenant tenant = tenantRepository.findById(tenantId).orElse(null);
        if (tenant == null) {
            throw new IllegalArgumentException("租户不存在: " + tenantId);
        }
        if (StringUtils.isNotBlank(permission)) {
            OciPermissions.require(tenant, permission);
        }
        return tenant;
    }

    private static String requireCompartmentId(Tenant tenant) {
        String id = StringUtils.trimToNull(tenant.getTenancy());
        if (id == null) {
            throw new IllegalArgumentException("租户缺少 Tenancy OCID");
        }
        return id;
    }

    private static String requireText(String value, String message) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    private <R> R withMonitoring(Tenant tenant, Function<Monitoring, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Monitoring client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = monitoringClientFactory.apply(provider);
            return action.apply(client);
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI Monitoring 客户端异常: {}", e.getMessage());
        }
    }

    private static String formatDate(Date date) {
        if (date == null) {
            return null;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }
}
