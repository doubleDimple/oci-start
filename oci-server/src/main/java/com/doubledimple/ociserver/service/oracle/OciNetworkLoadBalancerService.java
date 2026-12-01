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
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.PublicIp;
import com.oracle.bmc.core.model.Subnet;
import com.oracle.bmc.core.model.Vnic;
import com.oracle.bmc.core.model.VnicAttachment;
import com.oracle.bmc.core.requests.GetVnicRequest;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.requests.ListPublicIpsRequest;
import com.oracle.bmc.core.requests.ListSubnetsRequest;
import com.oracle.bmc.core.requests.ListVnicAttachmentsRequest;
import com.oracle.bmc.networkloadbalancer.NetworkLoadBalancer;
import com.oracle.bmc.networkloadbalancer.NetworkLoadBalancerClient;
import com.oracle.bmc.networkloadbalancer.model.Backend;
import com.oracle.bmc.networkloadbalancer.model.BackendSet;
import com.oracle.bmc.networkloadbalancer.model.CreateBackendDetails;
import com.oracle.bmc.networkloadbalancer.model.CreateBackendSetDetails;
import com.oracle.bmc.networkloadbalancer.model.CreateListenerDetails;
import com.oracle.bmc.networkloadbalancer.model.CreateNetworkLoadBalancerDetails;
import com.oracle.bmc.networkloadbalancer.model.HealthCheckProtocols;
import com.oracle.bmc.networkloadbalancer.model.HealthChecker;
import com.oracle.bmc.networkloadbalancer.model.HealthCheckerDetails;
import com.oracle.bmc.networkloadbalancer.model.IpAddress;
import com.oracle.bmc.networkloadbalancer.model.Listener;
import com.oracle.bmc.networkloadbalancer.model.ListenerProtocols;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancerHealth;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancerSummary;
import com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancingPolicy;
import com.oracle.bmc.networkloadbalancer.model.ReservedIP;
import com.oracle.bmc.networkloadbalancer.requests.CreateBackendRequest;
import com.oracle.bmc.networkloadbalancer.requests.CreateBackendSetRequest;
import com.oracle.bmc.networkloadbalancer.requests.CreateListenerRequest;
import com.oracle.bmc.networkloadbalancer.requests.CreateNetworkLoadBalancerRequest;
import com.oracle.bmc.networkloadbalancer.requests.DeleteBackendRequest;
import com.oracle.bmc.networkloadbalancer.requests.DeleteBackendSetRequest;
import com.oracle.bmc.networkloadbalancer.requests.DeleteListenerRequest;
import com.oracle.bmc.networkloadbalancer.requests.DeleteNetworkLoadBalancerRequest;
import com.oracle.bmc.networkloadbalancer.requests.GetNetworkLoadBalancerHealthRequest;
import com.oracle.bmc.networkloadbalancer.requests.GetNetworkLoadBalancerRequest;
import com.oracle.bmc.networkloadbalancer.requests.ListNetworkLoadBalancersRequest;
import com.oracle.bmc.networkloadbalancer.responses.CreateNetworkLoadBalancerResponse;
import com.oracle.bmc.networkloadbalancer.responses.GetNetworkLoadBalancerHealthResponse;
import com.oracle.bmc.networkloadbalancer.responses.GetNetworkLoadBalancerResponse;
import com.oracle.bmc.networkloadbalancer.responses.ListNetworkLoadBalancersResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * OCI 四层网络负载均衡器 (Network Load Balancer / NLB) 管理服务（Always Free 免费 1 个不限带宽）：
 * - 查看 NLB 列表、健康状态、公私网 IP、监听器与后端集详情
 * - 创建/删除 NLB（支持绑定免费保留公网 IP）
 * - 创建/删除监听器 (TCP / UDP / TCP_AND_UDP / ANY)、后端集 (BackendSet) 与后端服务器 (Backend)
 */
@Slf4j
@Service
public class OciNetworkLoadBalancerService {

    public static final int FREE_NLB_LIMIT = 1;

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, NetworkLoadBalancer> nlbClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory;
    private final BiFunction<Tenant, String, List<String>> compartmentIdsResolver;

    @Autowired
    public OciNetworkLoadBalancerService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> NetworkLoadBalancerClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> VirtualNetworkClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> ComputeClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                OciNetworkLoadBalancerService::defaultResolveCompartmentIds
        );
    }

    OciNetworkLoadBalancerService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, NetworkLoadBalancer> nlbClientFactory,
            Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory) {
        this(
                tenantRepository,
                providerFactory,
                nlbClientFactory,
                vcnClientFactory,
                computeClientFactory,
                (tenant, rootId) -> Collections.singletonList(rootId)
        );
    }

    OciNetworkLoadBalancerService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, NetworkLoadBalancer> nlbClientFactory,
            Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory,
            BiFunction<Tenant, String, List<String>> compartmentIdsResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.nlbClientFactory = nlbClientFactory;
        this.vcnClientFactory = vcnClientFactory;
        this.computeClientFactory = computeClientFactory;
        this.compartmentIdsResolver = compartmentIdsResolver;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String compartmentId = requireCompartmentId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        NetworkLoadBalancer nlbClient = null;
        VirtualNetwork vcnClient = null;
        Compute computeClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            nlbClient = nlbClientFactory.apply(provider);
            vcnClient = vcnClientFactory.apply(provider);
            computeClient = computeClientFactory.apply(provider);

            List<String> compartmentIds = compartmentIdsResolver.apply(tenant, compartmentId);
            List<NetworkLoadBalancerSummary> rawNlbs = new ArrayList<>();
            Set<String> seenNlbIds = new LinkedHashSet<>();
            for (String cid : compartmentIds) {
                try {
                    ListNetworkLoadBalancersResponse listResp = nlbClient.listNetworkLoadBalancers(
                            ListNetworkLoadBalancersRequest.builder()
                                    .compartmentId(cid)
                                    .limit(100)
                                    .build()
                    );
                    if (listResp != null
                            && listResp.getNetworkLoadBalancerCollection() != null
                            && listResp.getNetworkLoadBalancerCollection().getItems() != null) {
                        for (NetworkLoadBalancerSummary item : listResp.getNetworkLoadBalancerCollection().getItems()) {
                            if (item != null && item.getId() != null && seenNlbIds.add(item.getId())) {
                                rawNlbs.add(item);
                            }
                        }
                    }
                } catch (Exception e) {
                    if (cid.equals(compartmentId) && compartmentIds.size() == 1) {
                        throw e;
                    }
                    log.debug("子区间 NLB 查询跳过 compartmentId={}: {}", cid, e.getMessage());
                }
            }

            int activeCount = 0;
            int publicCount = 0;
            int privateCount = 0;
            List<Map<String, Object>> nlbs = new ArrayList<>();
            for (NetworkLoadBalancerSummary item : rawNlbs) {
                String state = item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "";
                if ("DELETED".equalsIgnoreCase(state)) {
                    continue;
                }
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    activeCount++;
                }
                if (Boolean.TRUE.equals(item.getIsPrivate())) {
                    privateCount++;
                } else {
                    publicCount++;
                }
                String healthStatus = null;
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    try {
                        GetNetworkLoadBalancerHealthResponse hr = nlbClient.getNetworkLoadBalancerHealth(
                                GetNetworkLoadBalancerHealthRequest.builder()
                                        .networkLoadBalancerId(item.getId())
                                        .build()
                        );
                        if (hr != null && hr.getNetworkLoadBalancerHealth() != null
                                && hr.getNetworkLoadBalancerHealth().getStatus() != null) {
                            healthStatus = hr.getNetworkLoadBalancerHealth().getStatus().getValue();
                        }
                    } catch (Exception e) {
                        log.debug("查询 NLB 健康状态失败 id={}: {}", item.getId(), e.getMessage());
                    }
                }
                nlbs.add(serializeNlbSummary(item, healthStatus));
            }

            List<Map<String, Object>> subnets = loadSubnets(vcnClient, compartmentIds);
            List<Map<String, Object>> reservedIps = loadAvailableReservedIps(vcnClient, compartmentIds);
            List<Map<String, Object>> instanceTargets = loadInstanceTargets(computeClient, vcnClient, compartmentIds);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalCount", nlbs.size());
            summary.put("activeCount", activeCount);
            summary.put("publicCount", publicCount);
            summary.put("privateCount", privateCount);
            summary.put("freeLimit", FREE_NLB_LIMIT);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", compartmentId);
            result.put("region", tenant.getRegion());
            result.put("canManage", OciPermissions.allows(tenant, "NETWORK_MANAGE"));
            result.put("summary", summary);
            result.put("nlbs", nlbs);
            result.put("subnets", subnets);
            result.put("reservedIps", reservedIps);
            result.put("instanceTargets", instanceTargets);
            return result;
        } finally {
            closeQuietly(computeClient);
            closeQuietly(vcnClient);
            closeQuietly(nlbClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> getDetail(Long tenantId, String nlbId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String id = requireText(nlbId, "NLB ID 不能为空");
        return withNlb(tenant, client -> {
            GetNetworkLoadBalancerResponse resp = client.getNetworkLoadBalancer(
                    GetNetworkLoadBalancerRequest.builder().networkLoadBalancerId(id).build()
            );
            String healthStatus = null;
            try {
                GetNetworkLoadBalancerHealthResponse hr = client.getNetworkLoadBalancerHealth(
                        GetNetworkLoadBalancerHealthRequest.builder().networkLoadBalancerId(id).build()
                );
                if (hr != null && hr.getNetworkLoadBalancerHealth() != null
                        && hr.getNetworkLoadBalancerHealth().getStatus() != null) {
                    healthStatus = hr.getNetworkLoadBalancerHealth().getStatus().getValue();
                }
            } catch (Exception ignored) {
                // ignore health error on provisioning NLB
            }
            return serializeNlbDetail(resp.getNetworkLoadBalancer(), healthStatus);
        });
    }

    public Map<String, Object> createNlb(
            Long tenantId,
            String displayName,
            String subnetId,
            Boolean isPrivate,
            String reservedIpId,
            Boolean isPreserveSourceDestination) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String compartmentId = requireCompartmentId(tenant);
        String name = requireText(displayName, "负载均衡器名称不能为空");
        String subnet = requireText(subnetId, "请选择所在子网");

        CreateNetworkLoadBalancerDetails.Builder details = CreateNetworkLoadBalancerDetails.builder()
                .compartmentId(compartmentId)
                .displayName(name)
                .subnetId(subnet)
                .isPrivate(Boolean.TRUE.equals(isPrivate))
                .isPreserveSourceDestination(Boolean.TRUE.equals(isPreserveSourceDestination));

        if (!Boolean.TRUE.equals(isPrivate) && StringUtils.isNotBlank(reservedIpId)) {
            details.reservedIps(Collections.singletonList(
                    ReservedIP.builder().id(reservedIpId.trim()).build()
            ));
        }

        return withNlb(tenant, client -> {
            CreateNetworkLoadBalancerResponse resp = client.createNetworkLoadBalancer(
                    CreateNetworkLoadBalancerRequest.builder()
                            .createNetworkLoadBalancerDetails(details.build())
                            .build()
            );
            Map<String, Object> out = serializeNlbDetail(resp.getNetworkLoadBalancer(), null);
            out.put("workRequestId", resp.getOpcWorkRequestId());
            return out;
        });
    }

    public void deleteNlb(Long tenantId, String nlbId) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        withNlb(tenant, client -> {
            client.deleteNetworkLoadBalancer(DeleteNetworkLoadBalancerRequest.builder()
                    .networkLoadBalancerId(id)
                    .build());
            return null;
        });
    }

    public Map<String, Object> createBackendSet(
            Long tenantId,
            String nlbId,
            String name,
            String policy,
            Boolean isPreserveSource,
            String healthProtocol,
            Integer healthPort,
            String healthUrlPath,
            Integer intervalInMillis,
            Integer timeoutInMillis,
            Integer retries) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String bsName = requireText(name, "后端集名称不能为空");

        HealthCheckProtocols hcProtocol = parseHealthProtocol(healthProtocol);
        HealthCheckerDetails.Builder hc = HealthCheckerDetails.builder()
                .protocol(hcProtocol)
                .port(healthPort != null && healthPort >= 0 && healthPort <= 65535 ? healthPort : 80)
                .intervalInMillis(intervalInMillis != null && intervalInMillis >= 1000 ? intervalInMillis : 10000)
                .timeoutInMillis(timeoutInMillis != null && timeoutInMillis >= 1000 ? timeoutInMillis : 3000)
                .retries(retries != null && retries >= 1 ? retries : 3);
        if (hcProtocol == HealthCheckProtocols.Http || hcProtocol == HealthCheckProtocols.Https) {
            hc.urlPath(StringUtils.defaultIfBlank(healthUrlPath, "/"));
            hc.returnCode(200);
        }

        CreateBackendSetDetails details = CreateBackendSetDetails.builder()
                .name(bsName)
                .policy(parsePolicy(policy))
                .isPreserveSource(isPreserveSource == null || isPreserveSource)
                .healthChecker(hc.build())
                .build();

        return withNlb(tenant, client -> {
            client.createBackendSet(CreateBackendSetRequest.builder()
                    .networkLoadBalancerId(id)
                    .createBackendSetDetails(details)
                    .build());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("name", bsName);
            res.put("policy", details.getPolicy().getValue());
            return res;
        });
    }

    public void deleteBackendSet(Long tenantId, String nlbId, String backendSetName) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String bsName = requireText(backendSetName, "后端集名称不能为空");
        withNlb(tenant, client -> {
            client.deleteBackendSet(DeleteBackendSetRequest.builder()
                    .networkLoadBalancerId(id)
                    .backendSetName(bsName)
                    .build());
            return null;
        });
    }

    public Map<String, Object> createListener(
            Long tenantId,
            String nlbId,
            String name,
            String defaultBackendSetName,
            Integer port,
            String protocol) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String listenerName = requireText(name, "监听器名称不能为空");
        String bsName = requireText(defaultBackendSetName, "请选择关联后端集");
        ListenerProtocols proto = parseListenerProtocol(protocol);
        int listenPort = port != null ? port : 80;
        if (listenPort < 0 || listenPort > 65535) {
            throw new IllegalArgumentException("监听端口必须在 0 ~ 65535 之间");
        }
        if (listenPort == 0 && proto != ListenerProtocols.Any) {
            throw new IllegalArgumentException("仅 ANY 协议支持全端口 0 监听");
        }

        CreateListenerDetails details = CreateListenerDetails.builder()
                .name(listenerName)
                .defaultBackendSetName(bsName)
                .port(listenPort)
                .protocol(proto)
                .build();

        return withNlb(tenant, client -> {
            client.createListener(CreateListenerRequest.builder()
                    .networkLoadBalancerId(id)
                    .createListenerDetails(details)
                    .build());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("name", listenerName);
            res.put("port", listenPort);
            res.put("protocol", proto.getValue());
            res.put("defaultBackendSetName", bsName);
            return res;
        });
    }

    public void deleteListener(Long tenantId, String nlbId, String listenerName) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String name = requireText(listenerName, "监听器名称不能为空");
        withNlb(tenant, client -> {
            client.deleteListener(DeleteListenerRequest.builder()
                    .networkLoadBalancerId(id)
                    .listenerName(name)
                    .build());
            return null;
        });
    }

    public Map<String, Object> createBackend(
            Long tenantId,
            String nlbId,
            String backendSetName,
            String ipAddress,
            String targetId,
            Integer port,
            Integer weight) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String bsName = requireText(backendSetName, "后端集名称不能为空");
        String ip = StringUtils.trimToNull(ipAddress);
        String target = StringUtils.trimToNull(targetId);
        if (ip == null && target == null) {
            throw new IllegalArgumentException("请填写后端服务器内网 IP 或选择目标实例");
        }
        int backendPort = port != null ? port : 80;
        if (backendPort < 0 || backendPort > 65535) {
            throw new IllegalArgumentException("后端端口必须在 0 ~ 65535 之间");
        }
        int backendWeight = weight != null && weight >= 1 && weight <= 100 ? weight : 1;

        CreateBackendDetails.Builder details = CreateBackendDetails.builder()
                .port(backendPort)
                .weight(backendWeight);
        if (ip != null) {
            details.ipAddress(ip);
        } else {
            details.targetId(target);
        }

        return withNlb(tenant, client -> {
            client.createBackend(CreateBackendRequest.builder()
                    .networkLoadBalancerId(id)
                    .backendSetName(bsName)
                    .createBackendDetails(details.build())
                    .build());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("backendSetName", bsName);
            res.put("ipAddress", ip);
            res.put("targetId", target);
            res.put("port", backendPort);
            res.put("weight", backendWeight);
            return res;
        });
    }

    public void deleteBackend(Long tenantId, String nlbId, String backendSetName, String backendName) {
        Tenant tenant = requireTenant(tenantId, "NETWORK_MANAGE");
        String id = requireText(nlbId, "NLB ID 不能为空");
        String bsName = requireText(backendSetName, "后端集名称不能为空");
        String bName = requireText(backendName, "后端节点名称不能为空");
        withNlb(tenant, client -> {
            client.deleteBackend(DeleteBackendRequest.builder()
                    .networkLoadBalancerId(id)
                    .backendSetName(bsName)
                    .backendName(bName)
                    .build());
            return null;
        });
    }

    private static List<String> defaultResolveCompartmentIds(Tenant tenant, String rootCompartmentId) {
        Set<String> ids = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(rootCompartmentId)) {
            ids.add(rootCompartmentId);
        }
        try {
            List<String> all = OciUtils.getAllCompartmentIds(tenant);
            if (all != null) {
                for (String cid : all) {
                    if (StringUtils.isNotBlank(cid)) {
                        ids.add(cid.trim());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("NLB 获取子区间失败 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        return new ArrayList<>(ids);
    }

    private List<Map<String, Object>> loadSubnets(VirtualNetwork vcnClient, List<String> compartmentIds) {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String compartmentId : compartmentIds) {
            try {
                List<Subnet> subnets = vcnClient.listSubnets(ListSubnetsRequest.builder()
                        .compartmentId(compartmentId)
                        .build()).getItems();
                if (subnets != null) {
                    for (Subnet s : subnets) {
                        if (s == null || s.getId() == null || !seen.add(s.getId())) {
                            continue;
                        }
                        if (s.getLifecycleState() == Subnet.LifecycleState.Terminated) {
                            continue;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", s.getId());
                        row.put("displayName", StringUtils.defaultIfBlank(s.getDisplayName(), s.getId()));
                        row.put("cidrBlock", s.getCidrBlock());
                        row.put("isPublic", !Boolean.TRUE.equals(s.getProhibitPublicIpOnVnic()));
                        list.add(row);
                    }
                }
            } catch (Exception e) {
                log.debug("查询子网列表失败 compartmentId={}: {}", compartmentId, e.getMessage());
            }
        }
        return list;
    }

    private List<Map<String, Object>> loadAvailableReservedIps(VirtualNetwork vcnClient, List<String> compartmentIds) {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String compartmentId : compartmentIds) {
            try {
                List<PublicIp> ips = vcnClient.listPublicIps(ListPublicIpsRequest.builder()
                        .scope(ListPublicIpsRequest.Scope.Region)
                        .compartmentId(compartmentId)
                        .build()).getItems();
                if (ips != null) {
                    for (PublicIp ip : ips) {
                        if (ip == null || ip.getId() == null || !seen.add(ip.getId())) {
                            continue;
                        }
                        if (ip.getLifecycleState() == PublicIp.LifecycleState.Available) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("id", ip.getId());
                            row.put("ipAddress", ip.getIpAddress());
                            row.put("displayName", StringUtils.defaultIfBlank(ip.getDisplayName(), ip.getIpAddress()));
                            list.add(row);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("查询可用保留公网 IP 失败 compartmentId={}: {}", compartmentId, e.getMessage());
            }
        }
        return list;
    }

    private List<Map<String, Object>> loadInstanceTargets(Compute computeClient, VirtualNetwork vcnClient, List<String> compartmentIds) {
        List<Map<String, Object>> targets = new ArrayList<>();
        Set<String> seenTargetKeys = new LinkedHashSet<>();
        for (String compartmentId : compartmentIds) {
            try {
                List<Instance> instances = computeClient.listInstances(ListInstancesRequest.builder()
                        .compartmentId(compartmentId)
                        .build()).getItems();
                if (instances == null || instances.isEmpty()) {
                    continue;
                }
                Map<String, Instance> activeById = new HashMap<>();
                for (Instance ins : instances) {
                    if (ins.getLifecycleState() == Instance.LifecycleState.Running
                            || ins.getLifecycleState() == Instance.LifecycleState.Stopped) {
                        activeById.put(ins.getId(), ins);
                    }
                }
                if (activeById.isEmpty()) {
                    continue;
                }
                List<VnicAttachment> attachments = computeClient.listVnicAttachments(ListVnicAttachmentsRequest.builder()
                        .compartmentId(compartmentId)
                        .build()).getItems();
                if (attachments == null) {
                    continue;
                }
                for (VnicAttachment att : attachments) {
                    if (att.getLifecycleState() != VnicAttachment.LifecycleState.Attached) {
                        continue;
                    }
                    Instance ins = activeById.get(att.getInstanceId());
                    if (ins == null || StringUtils.isBlank(att.getVnicId())) {
                        continue;
                    }
                    try {
                        Vnic vnic = vcnClient.getVnic(GetVnicRequest.builder().vnicId(att.getVnicId()).build()).getVnic();
                        if (vnic != null && StringUtils.isNotBlank(vnic.getPrivateIp())
                                && seenTargetKeys.add(ins.getId() + "|" + vnic.getPrivateIp())) {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("instanceId", ins.getId());
                            item.put("displayName", StringUtils.defaultIfBlank(ins.getDisplayName(), ins.getId()));
                            item.put("privateIp", vnic.getPrivateIp());
                            item.put("publicIp", vnic.getPublicIp());
                            item.put("state", ins.getLifecycleState().getValue());
                            targets.add(item);
                        }
                    } catch (Exception ignored) {
                        // skip inaccessible vnic
                    }
                }
            } catch (Exception e) {
                log.debug("查询可选后端实例失败 compartmentId={}: {}", compartmentId, e.getMessage());
            }
        }
        return targets;
    }

    private Map<String, Object> serializeNlbSummary(NetworkLoadBalancerSummary nlb, String healthStatus) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", nlb.getId());
        row.put("displayName", nlb.getDisplayName());
        row.put("lifecycleState", nlb.getLifecycleState() != null ? nlb.getLifecycleState().getValue() : null);
        row.put("healthStatus", healthStatus);
        row.put("isPrivate", Boolean.TRUE.equals(nlb.getIsPrivate()));
        row.put("isPreserveSourceDestination", Boolean.TRUE.equals(nlb.getIsPreserveSourceDestination()));
        row.put("subnetId", nlb.getSubnetId());
        row.put("ipAddresses", serializeIps(nlb.getIpAddresses()));
        List<Map<String, Object>> listeners = serializeListeners(nlb.getListeners());
        List<Map<String, Object>> backendSets = serializeBackendSets(nlb.getBackendSets());
        int totalBackends = 0;
        for (Map<String, Object> bs : backendSets) {
            Object bObj = bs.get("backends");
            if (bObj instanceof List) {
                totalBackends += ((List<?>) bObj).size();
            }
        }
        row.put("listeners", listeners);
        row.put("backendSets", backendSets);
        row.put("listenerCount", listeners.size());
        row.put("backendSetCount", backendSets.size());
        row.put("backendCount", totalBackends);
        row.put("timeCreated", formatDate(nlb.getTimeCreated()));
        return row;
    }

    private Map<String, Object> serializeNlbDetail(
            com.oracle.bmc.networkloadbalancer.model.NetworkLoadBalancer nlb,
            String healthStatus) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (nlb == null) {
            return row;
        }
        row.put("id", nlb.getId());
        row.put("displayName", nlb.getDisplayName());
        row.put("lifecycleState", nlb.getLifecycleState() != null ? nlb.getLifecycleState().getValue() : null);
        row.put("healthStatus", healthStatus);
        row.put("isPrivate", Boolean.TRUE.equals(nlb.getIsPrivate()));
        row.put("isPreserveSourceDestination", Boolean.TRUE.equals(nlb.getIsPreserveSourceDestination()));
        row.put("subnetId", nlb.getSubnetId());
        row.put("ipAddresses", serializeIps(nlb.getIpAddresses()));
        List<Map<String, Object>> listeners = serializeListeners(nlb.getListeners());
        List<Map<String, Object>> backendSets = serializeBackendSets(nlb.getBackendSets());
        row.put("listeners", listeners);
        row.put("backendSets", backendSets);
        row.put("listenerCount", listeners.size());
        row.put("backendSetCount", backendSets.size());
        row.put("timeCreated", formatDate(nlb.getTimeCreated()));
        return row;
    }

    private static List<Map<String, Object>> serializeIps(List<IpAddress> ips) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (ips == null) {
            return list;
        }
        for (IpAddress ip : ips) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ipAddress", ip.getIpAddress());
            item.put("isPublic", Boolean.TRUE.equals(ip.getIsPublic()));
            item.put("ipVersion", ip.getIpVersion() != null ? ip.getIpVersion().getValue() : "IPV4");
            item.put("reservedIpId", ip.getReservedIp() != null ? ip.getReservedIp().getId() : null);
            list.add(item);
        }
        return list;
    }

    private static List<Map<String, Object>> serializeListeners(Map<String, Listener> map) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (map == null) {
            return list;
        }
        for (Listener l : map.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", l.getName());
            item.put("port", l.getPort());
            item.put("protocol", l.getProtocol() != null ? l.getProtocol().getValue() : null);
            item.put("defaultBackendSetName", l.getDefaultBackendSetName());
            list.add(item);
        }
        return list;
    }

    private static List<Map<String, Object>> serializeBackendSets(Map<String, BackendSet> map) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (map == null) {
            return list;
        }
        for (BackendSet bs : map.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", bs.getName());
            item.put("policy", bs.getPolicy() != null ? bs.getPolicy().getValue() : null);
            item.put("isPreserveSource", Boolean.TRUE.equals(bs.getIsPreserveSource()));
            HealthChecker hc = bs.getHealthChecker();
            if (hc != null) {
                Map<String, Object> hcMap = new LinkedHashMap<>();
                hcMap.put("protocol", hc.getProtocol() != null ? hc.getProtocol().getValue() : null);
                hcMap.put("port", hc.getPort());
                hcMap.put("urlPath", hc.getUrlPath());
                hcMap.put("intervalInMillis", hc.getIntervalInMillis());
                hcMap.put("timeoutInMillis", hc.getTimeoutInMillis());
                hcMap.put("retries", hc.getRetries());
                item.put("healthChecker", hcMap);
            }
            List<Map<String, Object>> backends = new ArrayList<>();
            if (bs.getBackends() != null) {
                for (Backend b : bs.getBackends()) {
                    Map<String, Object> bMap = new LinkedHashMap<>();
                    bMap.put("name", b.getName());
                    bMap.put("ipAddress", b.getIpAddress());
                    bMap.put("targetId", b.getTargetId());
                    bMap.put("port", b.getPort());
                    bMap.put("weight", b.getWeight());
                    bMap.put("isDrain", Boolean.TRUE.equals(b.getIsDrain()));
                    bMap.put("isBackup", Boolean.TRUE.equals(b.getIsBackup()));
                    bMap.put("isOffline", Boolean.TRUE.equals(b.getIsOffline()));
                    backends.add(bMap);
                }
            }
            item.put("backends", backends);
            list.add(item);
        }
        return list;
    }

    private static NetworkLoadBalancingPolicy parsePolicy(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty()) {
            return NetworkLoadBalancingPolicy.FiveTuple;
        }
        for (NetworkLoadBalancingPolicy p : NetworkLoadBalancingPolicy.values()) {
            if (p.getValue().equalsIgnoreCase(val) || p.name().equalsIgnoreCase(val)) {
                return p;
            }
        }
        throw new IllegalArgumentException("不支持的负载均衡策略: " + raw);
    }

    private static HealthCheckProtocols parseHealthProtocol(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty()) {
            return HealthCheckProtocols.Tcp;
        }
        for (HealthCheckProtocols p : HealthCheckProtocols.values()) {
            if (p.getValue().equalsIgnoreCase(val) || p.name().equalsIgnoreCase(val)) {
                return p;
            }
        }
        throw new IllegalArgumentException("不支持的健康检查协议: " + raw);
    }

    private static ListenerProtocols parseListenerProtocol(String raw) {
        String val = StringUtils.trimToEmpty(raw);
        if (val.isEmpty()) {
            return ListenerProtocols.Tcp;
        }
        for (ListenerProtocols p : ListenerProtocols.values()) {
            if (p.getValue().equalsIgnoreCase(val) || p.name().equalsIgnoreCase(val)) {
                return p;
            }
        }
        throw new IllegalArgumentException("不支持的监听器协议: " + raw);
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

    private <R> R withNlb(Tenant tenant, Function<NetworkLoadBalancer, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        NetworkLoadBalancer client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = nlbClientFactory.apply(provider);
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
            log.debug("关闭 OCI NLB 相关客户端异常: {}", e.getMessage());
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
