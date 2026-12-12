package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.vnmonitoring.VnMonitoring;
import com.oracle.bmc.vnmonitoring.VnMonitoringClient;
import com.oracle.bmc.vnmonitoring.model.AdhocGetPathAnalysisDetails;
import com.oracle.bmc.vnmonitoring.model.AllowedSecurityAction;
import com.oracle.bmc.vnmonitoring.model.CreatePathAnalyzerTestDetails;
import com.oracle.bmc.vnmonitoring.model.DeniedSecurityAction;
import com.oracle.bmc.vnmonitoring.model.DeniedSecurityActionDetails;
import com.oracle.bmc.vnmonitoring.model.Endpoint;
import com.oracle.bmc.vnmonitoring.model.ForwardedRoutingAction;
import com.oracle.bmc.vnmonitoring.model.IcmpProtocolParameters;
import com.oracle.bmc.vnmonitoring.model.IndeterminateRoutingAction;
import com.oracle.bmc.vnmonitoring.model.IpAddressEndpoint;
import com.oracle.bmc.vnmonitoring.model.NoRouteRoutingAction;
import com.oracle.bmc.vnmonitoring.model.NoRouteRoutingActionDetails;
import com.oracle.bmc.vnmonitoring.model.OperationStatus;
import com.oracle.bmc.vnmonitoring.model.Path;
import com.oracle.bmc.vnmonitoring.model.PathAnalysisWorkRequestResult;
import com.oracle.bmc.vnmonitoring.model.PathAnalyzerTest;
import com.oracle.bmc.vnmonitoring.model.PathAnalyzerTestSummary;
import com.oracle.bmc.vnmonitoring.model.ProtocolParameters;
import com.oracle.bmc.vnmonitoring.model.QueryOptions;
import com.oracle.bmc.vnmonitoring.model.RoutingAction;
import com.oracle.bmc.vnmonitoring.model.SecurityAction;
import com.oracle.bmc.vnmonitoring.model.SubnetEndpoint;
import com.oracle.bmc.vnmonitoring.model.TcpProtocolParameters;
import com.oracle.bmc.vnmonitoring.model.TrafficNode;
import com.oracle.bmc.vnmonitoring.model.TrafficRoute;
import com.oracle.bmc.vnmonitoring.model.UdpProtocolParameters;
import com.oracle.bmc.vnmonitoring.model.VisibleTrafficNode;
import com.oracle.bmc.vnmonitoring.model.VnicEndpoint;
import com.oracle.bmc.vnmonitoring.model.WorkRequest;
import com.oracle.bmc.vnmonitoring.model.WorkRequestResult;
import com.oracle.bmc.vnmonitoring.model.ZprAllowedSecurityAction;
import com.oracle.bmc.vnmonitoring.model.ZprDeniedSecurityAction;
import com.oracle.bmc.vnmonitoring.requests.CreatePathAnalyzerTestRequest;
import com.oracle.bmc.vnmonitoring.requests.DeletePathAnalyzerTestRequest;
import com.oracle.bmc.vnmonitoring.requests.GetPathAnalysisRequest;
import com.oracle.bmc.vnmonitoring.requests.GetWorkRequestRequest;
import com.oracle.bmc.vnmonitoring.requests.ListPathAnalyzerTestsRequest;
import com.oracle.bmc.vnmonitoring.requests.ListWorkRequestResultsRequest;
import com.oracle.bmc.vnmonitoring.responses.CreatePathAnalyzerTestResponse;
import com.oracle.bmc.vnmonitoring.responses.GetPathAnalysisResponse;
import com.oracle.bmc.vnmonitoring.responses.GetWorkRequestResponse;
import com.oracle.bmc.vnmonitoring.responses.ListPathAnalyzerTestsResponse;
import com.oracle.bmc.vnmonitoring.responses.ListWorkRequestResultsResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI Network Path Analyzer (VnMonitoring API) 无侵入式网络路径与安全规则诊断服务：
 * - 即时分析源/目的 IP 或 VNIC 间在 TCP / UDP / ICMP 协议下的双向连通性
 * - 逐跳解析路由表（Route Table）、安全列表（Security List）、NSG 与 ZPR 阻断原因
 * - 管理当前区域下已保存的 Path Analyzer Test 列表（查询、保存、删除）
 */
@Slf4j
@Service
public class OciNetworkPathService {

    private static final int PROTO_ICMP = 1;
    private static final int PROTO_TCP = 6;
    private static final int PROTO_UDP = 17;

    private static final long DEFAULT_POLL_INTERVAL_MS = 800L;
    private static final int DEFAULT_MAX_POLL_ATTEMPTS = 25;

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, VnMonitoring> vnClientFactory;
    private final long pollIntervalMs;
    private final int maxPollAttempts;

    @Autowired
    public OciNetworkPathService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> VnMonitoringClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                DEFAULT_POLL_INTERVAL_MS,
                DEFAULT_MAX_POLL_ATTEMPTS
        );
    }

    OciNetworkPathService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, VnMonitoring> vnClientFactory,
            long pollIntervalMs,
            int maxPollAttempts) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.vnClientFactory = vnClientFactory;
        this.pollIntervalMs = Math.max(0L, pollIntervalMs);
        this.maxPollAttempts = Math.max(1, maxPollAttempts);
    }

    public Map<String, Object> runAdhocAnalysis(
            Long tenantId,
            String sourceType,
            String sourceAddress,
            String sourceVnicId,
            String destType,
            String destAddress,
            String destVnicId,
            String protocol,
            Integer sourcePort,
            Integer destPort,
            Integer icmpType,
            Integer icmpCode,
            Boolean biDirectional) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        int protoNum = resolveProtocolNumber(protocol);
        Endpoint sourceEndpoint = buildEndpoint("源端点", sourceType, sourceAddress, sourceVnicId);
        Endpoint destEndpoint = buildEndpoint("目的端点", destType, destAddress, destVnicId);
        ProtocolParameters protocolParams = buildProtocolParameters(protoNum, sourcePort, destPort, icmpType, icmpCode);
        boolean biDir = biDirectional == null || biDirectional;

        return withVnClient(tenant, client -> {
            AdhocGetPathAnalysisDetails details = AdhocGetPathAnalysisDetails.builder()
                    .compartmentId(tenancyId)
                    .protocol(protoNum)
                    .sourceEndpoint(sourceEndpoint)
                    .destinationEndpoint(destEndpoint)
                    .protocolParameters(protocolParams)
                    .queryOptions(QueryOptions.builder().isBiDirectionalAnalysis(biDir).build())
                    .build();

            GetPathAnalysisResponse initResp = client.getPathAnalysis(
                    GetPathAnalysisRequest.builder()
                            .getPathAnalysisDetails(details)
                            .build());
            String workRequestId = initResp != null ? initResp.getOpcWorkRequestId() : null;
            if (StringUtils.isBlank(workRequestId)) {
                throw new IllegalStateException("OCI 未返回路径分析任务 ID（opc-work-request-id）");
            }

            WorkRequest latestWr = pollWorkRequest(client, workRequestId);
            OperationStatus status = latestWr != null ? latestWr.getStatus() : null;

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("region", tenant.getRegion());
            result.put("workRequestId", workRequestId);
            result.put("workRequestStatus", status != null ? status.getValue() : "UNKNOWN");
            result.put("percentComplete", latestWr != null && latestWr.getPercentComplete() != null
                    ? latestWr.getPercentComplete() : 0f);
            result.put("protocol", protocolLabel(protoNum));
            result.put("protocolNumber", protoNum);
            result.put("biDirectional", biDir);
            result.put("sourceSummary", summarizeEndpoint(sourceEndpoint));
            result.put("destinationSummary", summarizeEndpoint(destEndpoint));
            result.put("analyzedAt", formatDate(new Date()));

            List<Map<String, Object>> paths = new ArrayList<>();
            List<Map<String, Object>> blockingHops = new ArrayList<>();
            String summaryStatus = "IN_PROGRESS";
            boolean overallReachable = false;

            if (status == OperationStatus.Succeeded) {
                ListWorkRequestResultsResponse resResp = client.listWorkRequestResults(
                        ListWorkRequestResultsRequest.builder()
                                .workRequestId(workRequestId)
                                .resultType(WorkRequestResult.ResultType.PathAnalysis)
                                .build());
                List<WorkRequestResult> items = resResp != null
                        && resResp.getWorkRequestResultCollection() != null
                        && resResp.getWorkRequestResultCollection().getItems() != null
                        ? resResp.getWorkRequestResultCollection().getItems()
                        : Collections.<WorkRequestResult>emptyList();

                for (WorkRequestResult item : items) {
                    if (item instanceof PathAnalysisWorkRequestResult) {
                        PathAnalysisWorkRequestResult pathRes = (PathAnalysisWorkRequestResult) item;
                        if (pathRes.getPaths() != null) {
                            for (Path p : pathRes.getPaths()) {
                                Map<String, Object> mappedPath = mapPath(p, blockingHops);
                                paths.add(mappedPath);
                            }
                        }
                    }
                }

                summaryStatus = computeSummaryStatus(paths, biDir);
                overallReachable = "REACHABLE".equals(summaryStatus);
            } else if (status == OperationStatus.Failed || status == OperationStatus.Canceled) {
                summaryStatus = status.getValue();
            }

            result.put("summaryStatus", summaryStatus);
            result.put("overallReachable", overallReachable);
            result.put("paths", paths);
            result.put("blockingHops", blockingHops);
            return result;
        });
    }

    public Map<String, Object> listSavedTests(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        return withVnClient(tenant, client -> {
            List<PathAnalyzerTestSummary> raw = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListPathAnalyzerTestsRequest.Builder req = ListPathAnalyzerTestsRequest.builder()
                        .compartmentId(tenancyId)
                        .limit(50)
                        .page(page);
                ListPathAnalyzerTestsResponse resp = client.listPathAnalyzerTests(req.build());
                if (resp != null && resp.getPathAnalyzerTestCollection() != null
                        && resp.getPathAnalyzerTestCollection().getItems() != null) {
                    raw.addAll(resp.getPathAnalyzerTestCollection().getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
                guard++;
            } while (StringUtils.isNotBlank(page) && guard < 10);

            List<Map<String, Object>> tests = new ArrayList<>();
            for (PathAnalyzerTestSummary item : raw) {
                if (item.getLifecycleState() != null
                        && "DELETED".equalsIgnoreCase(item.getLifecycleState().getValue())) {
                    continue;
                }
                tests.add(mapSavedTest(item));
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("region", tenant.getRegion());
            result.put("totalCount", tests.size());
            result.put("tests", tests);
            return result;
        });
    }

    public Map<String, Object> saveTest(
            Long tenantId,
            String displayName,
            String sourceType,
            String sourceAddress,
            String sourceVnicId,
            String destType,
            String destAddress,
            String destVnicId,
            String protocol,
            Integer sourcePort,
            Integer destPort,
            Integer icmpType,
            Integer icmpCode,
            Boolean biDirectional) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String trimmedName = StringUtils.trimToNull(displayName);
        if (trimmedName == null) {
            throw new IllegalArgumentException("测试名称不能为空");
        }
        int protoNum = resolveProtocolNumber(protocol);
        Endpoint sourceEndpoint = buildEndpoint("源端点", sourceType, sourceAddress, sourceVnicId);
        Endpoint destEndpoint = buildEndpoint("目的端点", destType, destAddress, destVnicId);
        ProtocolParameters protocolParams = buildProtocolParameters(protoNum, sourcePort, destPort, icmpType, icmpCode);
        boolean biDir = biDirectional == null || biDirectional;

        return withVnClient(tenant, client -> {
            CreatePathAnalyzerTestDetails details = CreatePathAnalyzerTestDetails.builder()
                    .compartmentId(tenancyId)
                    .displayName(trimmedName)
                    .protocol(protoNum)
                    .sourceEndpoint(sourceEndpoint)
                    .destinationEndpoint(destEndpoint)
                    .protocolParameters(protocolParams)
                    .queryOptions(QueryOptions.builder().isBiDirectionalAnalysis(biDir).build())
                    .build();

            CreatePathAnalyzerTestResponse resp = client.createPathAnalyzerTest(
                    CreatePathAnalyzerTestRequest.builder()
                            .createPathAnalyzerTestDetails(details)
                            .build());
            PathAnalyzerTest created = resp != null ? resp.getPathAnalyzerTest() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created != null ? created.getId() : null);
            out.put("displayName", created != null ? created.getDisplayName() : trimmedName);
            out.put("protocol", protocolLabel(protoNum));
            out.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "ACTIVE");
            return out;
        });
    }

    public void deleteSavedTest(Long tenantId, String testId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String trimmedId = StringUtils.trimToNull(testId);
        if (trimmedId == null) {
            throw new IllegalArgumentException("testId 不能为空");
        }
        withVnClient(tenant, client -> {
            client.deletePathAnalyzerTest(DeletePathAnalyzerTestRequest.builder()
                    .pathAnalyzerTestId(trimmedId)
                    .build());
            return null;
        });
    }

    private WorkRequest pollWorkRequest(VnMonitoring client, String workRequestId) {
        WorkRequest latest = null;
        for (int attempt = 0; attempt < maxPollAttempts; attempt++) {
            GetWorkRequestResponse resp = client.getWorkRequest(
                    GetWorkRequestRequest.builder().workRequestId(workRequestId).build());
            latest = resp != null ? resp.getWorkRequest() : null;
            OperationStatus status = latest != null ? latest.getStatus() : null;
            if (status == OperationStatus.Succeeded
                    || status == OperationStatus.Failed
                    || status == OperationStatus.Canceled) {
                return latest;
            }
            if (pollIntervalMs > 0L && attempt + 1 < maxPollAttempts) {
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return latest;
    }

    private Map<String, Object> mapPath(Path path, List<Map<String, Object>> blockingHops) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("forwardRoute", mapRoute(path != null ? path.getForwardRoute() : null, "FORWARD", blockingHops));
        out.put("returnRoute", mapRoute(path != null ? path.getReturnRoute() : null, "RETURN", blockingHops));
        return out;
    }

    private Map<String, Object> mapRoute(
            TrafficRoute route,
            String direction,
            List<Map<String, Object>> blockingHops) {
        if (route == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String status = route.getReachabilityStatus() != null
                ? route.getReachabilityStatus().getValue() : "INDETERMINATE";
        out.put("direction", direction);
        out.put("reachabilityStatus", status);
        out.put("description", StringUtils.defaultString(route.getRouteAnalysisDescription()));

        List<Map<String, Object>> nodes = new ArrayList<>();
        if (route.getNodes() != null) {
            int hopIdx = 1;
            for (TrafficNode node : route.getNodes()) {
                Map<String, Object> mappedNode = mapTrafficNode(node, hopIdx, direction);
                nodes.add(mappedNode);
                if (Boolean.TRUE.equals(mappedNode.get("blocked"))) {
                    blockingHops.add(mappedNode);
                }
                hopIdx++;
            }
        }
        out.put("hopCount", nodes.size());
        out.put("nodes", nodes);
        return out;
    }

    private Map<String, Object> mapTrafficNode(TrafficNode node, int hopIndex, String direction) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hopIndex", hopIndex);
        out.put("direction", direction);

        boolean visible = node instanceof VisibleTrafficNode;
        String entityId = visible ? ((VisibleTrafficNode) node).getEntityId() : null;
        String transformation = visible ? ((VisibleTrafficNode) node).getTransformationDescription() : null;

        out.put("visible", visible);
        out.put("entityId", StringUtils.defaultIfBlank(entityId, "HIDDEN_HOP"));
        out.put("entityType", detectEntityType(entityId));
        out.put("transformationDescription", StringUtils.defaultString(transformation));

        Map<String, Object> routing = mapRoutingAction(node.getNextHopRoutingAction());
        Map<String, Object> ingress = mapSecurityAction(node.getIngressSecurityAction());
        Map<String, Object> egress = mapSecurityAction(node.getEgressSecurityAction());
        Map<String, Object> zprIngress = mapSecurityAction(node.getZprIngressSecurityAction());
        Map<String, Object> zprEgress = mapSecurityAction(node.getZprEgressSecurityAction());

        out.put("routingAction", routing);
        out.put("ingressSecurityAction", ingress);
        out.put("egressSecurityAction", egress);
        if (zprIngress != null) {
            out.put("zprIngressSecurityAction", zprIngress);
        }
        if (zprEgress != null) {
            out.put("zprEgressSecurityAction", zprEgress);
        }

        List<String> blockReasons = new ArrayList<>();
        if (routing != null && "NO_ROUTE".equals(routing.get("action"))) {
            blockReasons.add("NO_ROUTE");
        }
        if (isDeniedAction(ingress)) {
            blockReasons.add("INGRESS_DENIED");
        }
        if (isDeniedAction(egress)) {
            blockReasons.add("EGRESS_DENIED");
        }
        if (isDeniedAction(zprIngress)) {
            blockReasons.add("ZPR_INGRESS_DENIED");
        }
        if (isDeniedAction(zprEgress)) {
            blockReasons.add("ZPR_EGRESS_DENIED");
        }
        out.put("blocked", !blockReasons.isEmpty());
        out.put("blockReasons", blockReasons);
        return out;
    }

    private Map<String, Object> mapRoutingAction(RoutingAction action) {
        if (action == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String actionName = "UNKNOWN";
        if (action instanceof ForwardedRoutingAction) {
            actionName = "FORWARDED";
        } else if (action instanceof NoRouteRoutingAction) {
            actionName = "NO_ROUTE";
            NoRouteRoutingActionDetails details = ((NoRouteRoutingAction) action).getNoRouteRoutingActionDetails();
            if (details != null) {
                if (StringUtils.isNotBlank(details.getEvaluatedVcnRouteTableId())) {
                    out.put("evaluatedVcnRouteTableId", details.getEvaluatedVcnRouteTableId());
                }
                if (StringUtils.isNotBlank(details.getEvaluatedDrgRouteTableId())) {
                    out.put("evaluatedDrgRouteTableId", details.getEvaluatedDrgRouteTableId());
                }
            }
        } else if (action instanceof IndeterminateRoutingAction) {
            actionName = "INDETERMINATE";
        }
        out.put("action", actionName);
        out.put("actionType", action.getActionType() != null ? action.getActionType().getValue() : null);
        return out;
    }

    private Map<String, Object> mapSecurityAction(SecurityAction action) {
        if (action == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String actionName = "UNKNOWN";
        if (action instanceof AllowedSecurityAction) {
            actionName = "ALLOWED";
        } else if (action instanceof DeniedSecurityAction) {
            actionName = "DENIED";
            DeniedSecurityActionDetails details = ((DeniedSecurityAction) action).getDeniedSecurityActionDetails();
            if (details != null) {
                if (details.getEvaluatedSecurityListIds() != null && !details.getEvaluatedSecurityListIds().isEmpty()) {
                    out.put("evaluatedSecurityListIds", details.getEvaluatedSecurityListIds());
                }
                if (details.getEvaluatedNsgIds() != null && !details.getEvaluatedNsgIds().isEmpty()) {
                    out.put("evaluatedNsgIds", details.getEvaluatedNsgIds());
                }
            }
        } else if (action instanceof ZprAllowedSecurityAction) {
            actionName = "ZPR_ALLOWED";
        } else if (action instanceof ZprDeniedSecurityAction) {
            actionName = "ZPR_DENIED";
        }
        out.put("action", actionName);
        out.put("actionType", action.getActionType() != null ? action.getActionType().getValue() : null);
        return out;
    }

    private static boolean isDeniedAction(Map<String, Object> actionMap) {
        if (actionMap == null) {
            return false;
        }
        Object action = actionMap.get("action");
        return "DENIED".equals(action) || "ZPR_DENIED".equals(action);
    }

    private Map<String, Object> mapSavedTest(PathAnalyzerTestSummary item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", item.getId());
        out.put("displayName", StringUtils.defaultString(item.getDisplayName()));
        int protoNum = item.getProtocol() != null ? item.getProtocol() : PROTO_TCP;
        out.put("protocolNumber", protoNum);
        out.put("protocol", protocolLabel(protoNum));
        out.put("sourceSummary", summarizeEndpoint(item.getSourceEndpoint()));
        out.put("destinationSummary", summarizeEndpoint(item.getDestinationEndpoint()));
        out.put("sourceEndpoint", extractEndpointFields(item.getSourceEndpoint()));
        out.put("destinationEndpoint", extractEndpointFields(item.getDestinationEndpoint()));
        out.put("protocolParameters", extractProtocolParams(item.getProtocolParameters()));
        out.put("biDirectional", item.getQueryOptions() == null
                || !Boolean.FALSE.equals(item.getQueryOptions().getIsBiDirectionalAnalysis()));
        out.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "ACTIVE");
        out.put("timeCreated", formatDate(item.getTimeCreated()));
        return out;
    }

    private static Map<String, Object> extractEndpointFields(Endpoint ep) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (ep instanceof IpAddressEndpoint) {
            out.put("type", "IP");
            out.put("address", ((IpAddressEndpoint) ep).getAddress());
        } else if (ep instanceof VnicEndpoint) {
            out.put("type", "VNIC");
            out.put("address", ((VnicEndpoint) ep).getAddress());
            out.put("vnicId", ((VnicEndpoint) ep).getVnicId());
        } else if (ep instanceof SubnetEndpoint) {
            out.put("type", "SUBNET");
            out.put("address", ((SubnetEndpoint) ep).getAddress());
            out.put("subnetId", ((SubnetEndpoint) ep).getSubnetId());
        } else {
            out.put("type", "OTHER");
        }
        return out;
    }

    private static Map<String, Object> extractProtocolParams(ProtocolParameters params) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (params instanceof TcpProtocolParameters) {
            TcpProtocolParameters tcp = (TcpProtocolParameters) params;
            out.put("sourcePort", tcp.getSourcePort());
            out.put("destPort", tcp.getDestinationPort());
        } else if (params instanceof UdpProtocolParameters) {
            UdpProtocolParameters udp = (UdpProtocolParameters) params;
            out.put("sourcePort", udp.getSourcePort());
            out.put("destPort", udp.getDestinationPort());
        } else if (params instanceof IcmpProtocolParameters) {
            IcmpProtocolParameters icmp = (IcmpProtocolParameters) params;
            out.put("icmpType", icmp.getIcmpType());
            out.put("icmpCode", icmp.getIcmpCode());
        }
        return out;
    }

    private static String computeSummaryStatus(List<Map<String, Object>> paths, boolean biDir) {
        if (paths.isEmpty()) {
            return "INDETERMINATE";
        }
        boolean anyUnreachable = false;
        boolean anyIndeterminate = false;
        for (Map<String, Object> p : paths) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fwd = (Map<String, Object>) p.get("forwardRoute");
            @SuppressWarnings("unchecked")
            Map<String, Object> ret = (Map<String, Object>) p.get("returnRoute");
            String fwdStatus = fwd != null ? String.valueOf(fwd.get("reachabilityStatus")) : "INDETERMINATE";
            if ("UNREACHABLE".equalsIgnoreCase(fwdStatus)) {
                anyUnreachable = true;
            } else if (!"REACHABLE".equalsIgnoreCase(fwdStatus)) {
                anyIndeterminate = true;
            }
            if (biDir && ret != null) {
                String retStatus = String.valueOf(ret.get("reachabilityStatus"));
                if ("UNREACHABLE".equalsIgnoreCase(retStatus)) {
                    anyUnreachable = true;
                } else if (!"REACHABLE".equalsIgnoreCase(retStatus)) {
                    anyIndeterminate = true;
                }
            }
        }
        if (anyUnreachable) {
            return "UNREACHABLE";
        }
        if (anyIndeterminate) {
            return "INDETERMINATE";
        }
        return "REACHABLE";
    }

    static int resolveProtocolNumber(String protocol) {
        String p = StringUtils.trimToEmpty(protocol).toUpperCase(Locale.ROOT);
        if (p.isEmpty() || "TCP".equals(p) || "6".equals(p)) {
            return PROTO_TCP;
        }
        if ("UDP".equals(p) || "17".equals(p)) {
            return PROTO_UDP;
        }
        if ("ICMP".equals(p) || "1".equals(p)) {
            return PROTO_ICMP;
        }
        throw new IllegalArgumentException("不支持的协议类型，仅支持 TCP / UDP / ICMP");
    }

    private static String protocolLabel(int protoNum) {
        if (protoNum == PROTO_TCP) return "TCP";
        if (protoNum == PROTO_UDP) return "UDP";
        if (protoNum == PROTO_ICMP) return "ICMP";
        return String.valueOf(protoNum);
    }

    private static Endpoint buildEndpoint(String label, String type, String address, String vnicId) {
        String resolvedType = StringUtils.trimToEmpty(type).toUpperCase(Locale.ROOT);
        if (resolvedType.isEmpty()) {
            resolvedType = "IP";
        }
        if ("VNIC".equals(resolvedType)) {
            String trimmedVnic = StringUtils.trimToNull(vnicId);
            if (trimmedVnic == null || !trimmedVnic.startsWith("ocid1.")) {
                throw new IllegalArgumentException(label + " VNIC OCID 格式不正确");
            }
            String trimmedAddr = StringUtils.trimToNull(address);
            if (trimmedAddr != null && !isValidIpAddress(trimmedAddr)) {
                throw new IllegalArgumentException(label + " IP 地址格式不正确");
            }
            VnicEndpoint.Builder builder = VnicEndpoint.builder().vnicId(trimmedVnic);
            if (trimmedAddr != null) {
                builder.address(trimmedAddr);
            }
            return builder.build();
        }
        if ("IP".equals(resolvedType)) {
            String trimmedAddr = StringUtils.trimToNull(address);
            if (trimmedAddr == null || !isValidIpAddress(trimmedAddr)) {
                throw new IllegalArgumentException(label + " IP 地址格式不正确");
            }
            return IpAddressEndpoint.builder().address(trimmedAddr).build();
        }
        throw new IllegalArgumentException(label + "端点类型仅支持 IP 或 VNIC");
    }

    private static ProtocolParameters buildProtocolParameters(
            int protoNum,
            Integer sourcePort,
            Integer destPort,
            Integer icmpType,
            Integer icmpCode) {
        if (protoNum == PROTO_TCP) {
            validatePort("目的端口", destPort, true);
            validatePort("源端口", sourcePort, false);
            TcpProtocolParameters.Builder b = TcpProtocolParameters.builder().destinationPort(destPort);
            if (sourcePort != null) {
                b.sourcePort(sourcePort);
            }
            return b.build();
        }
        if (protoNum == PROTO_UDP) {
            validatePort("目的端口", destPort, true);
            validatePort("源端口", sourcePort, false);
            UdpProtocolParameters.Builder b = UdpProtocolParameters.builder().destinationPort(destPort);
            if (sourcePort != null) {
                b.sourcePort(sourcePort);
            }
            return b.build();
        }
        int resolvedType = icmpType != null ? icmpType : 8;
        int resolvedCode = icmpCode != null ? icmpCode : 0;
        if (resolvedType < 0 || resolvedType > 255 || resolvedCode < 0 || resolvedCode > 255) {
            throw new IllegalArgumentException("ICMP Type / Code 必须在 0-255 范围内");
        }
        return IcmpProtocolParameters.builder()
                .icmpType(resolvedType)
                .icmpCode(resolvedCode)
                .build();
    }

    private static void validatePort(String label, Integer port, boolean required) {
        if (port == null) {
            if (required) {
                throw new IllegalArgumentException(label + "不能为空（1-65535）");
            }
            return;
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(label + "必须在 1-65535 之间");
        }
    }

    static boolean isValidIpAddress(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        String trimmed = value.trim();
        if (IPV4_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        if (trimmed.contains(":") && IPV6_CHARS.matcher(trimmed).matches()) {
            try {
                InetAddress.getByName(trimmed);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    private static String summarizeEndpoint(Endpoint ep) {
        if (ep instanceof IpAddressEndpoint) {
            return "IP " + StringUtils.defaultString(((IpAddressEndpoint) ep).getAddress());
        }
        if (ep instanceof VnicEndpoint) {
            VnicEndpoint v = (VnicEndpoint) ep;
            String suffix = StringUtils.isNotBlank(v.getAddress()) ? " (" + v.getAddress() + ")" : "";
            return "VNIC " + shortOcid(v.getVnicId()) + suffix;
        }
        if (ep instanceof SubnetEndpoint) {
            SubnetEndpoint s = (SubnetEndpoint) ep;
            return "SUBNET " + shortOcid(s.getSubnetId());
        }
        return ep != null ? ep.getClass().getSimpleName() : "-";
    }

    private static String shortOcid(String ocid) {
        if (StringUtils.isBlank(ocid) || ocid.length() <= 24) {
            return StringUtils.defaultString(ocid);
        }
        return ocid.substring(0, 14) + "..." + ocid.substring(ocid.length() - 8);
    }

    static String detectEntityType(String entityId) {
        if (StringUtils.isBlank(entityId)) {
            return "HIDDEN";
        }
        String lower = entityId.toLowerCase(Locale.ROOT);
        if (lower.startsWith("ocid1.vnic.")) return "VNIC";
        if (lower.startsWith("ocid1.subnet.")) return "SUBNET";
        if (lower.startsWith("ocid1.internetgateway.")) return "INTERNET_GATEWAY";
        if (lower.startsWith("ocid1.natgateway.")) return "NAT_GATEWAY";
        if (lower.startsWith("ocid1.servicegateway.")) return "SERVICE_GATEWAY";
        if (lower.startsWith("ocid1.drg.")) return "DRG";
        if (lower.startsWith("ocid1.drgattachment.")) return "DRG_ATTACHMENT";
        if (lower.startsWith("ocid1.localpeeringgateway.")) return "LPG";
        if (lower.startsWith("ocid1.loadbalancer.")) return "LOAD_BALANCER";
        if (lower.startsWith("ocid1.networkloadbalancer.")) return "NLB";
        if (lower.startsWith("ocid1.vcn.")) return "VCN";
        if (lower.startsWith("ocid1.")) {
            String[] parts = lower.split("\\.");
            if (parts.length > 1) {
                return parts[1].toUpperCase(Locale.ROOT);
            }
        }
        return "NODE";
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

    private <T> T withVnClient(Tenant tenant, Function<VnMonitoring, T> action) {
        TenantProxyBinder.applyForTenant(tenant);
        VnMonitoring client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = vnClientFactory.apply(provider);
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
