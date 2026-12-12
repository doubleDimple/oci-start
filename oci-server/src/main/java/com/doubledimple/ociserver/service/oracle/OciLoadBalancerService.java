package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.Subnet;
import com.oracle.bmc.core.requests.ListSubnetsRequest;
import com.oracle.bmc.core.responses.ListSubnetsResponse;
import com.oracle.bmc.loadbalancer.LoadBalancer;
import com.oracle.bmc.loadbalancer.LoadBalancerClient;
import com.oracle.bmc.loadbalancer.model.Backend;
import com.oracle.bmc.loadbalancer.model.BackendDetails;
import com.oracle.bmc.loadbalancer.model.BackendSet;
import com.oracle.bmc.loadbalancer.model.BackendSetDetails;
import com.oracle.bmc.loadbalancer.model.CreateBackendDetails;
import com.oracle.bmc.loadbalancer.model.CreateLoadBalancerDetails;
import com.oracle.bmc.loadbalancer.model.HealthChecker;
import com.oracle.bmc.loadbalancer.model.HealthCheckerDetails;
import com.oracle.bmc.loadbalancer.model.IpAddress;
import com.oracle.bmc.loadbalancer.model.Listener;
import com.oracle.bmc.loadbalancer.model.ListenerDetails;
import com.oracle.bmc.loadbalancer.model.LoadBalancerHealth;
import com.oracle.bmc.loadbalancer.model.ShapeDetails;
import com.oracle.bmc.loadbalancer.requests.CreateBackendRequest;
import com.oracle.bmc.loadbalancer.requests.CreateLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.DeleteBackendRequest;
import com.oracle.bmc.loadbalancer.requests.DeleteLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.GetLoadBalancerHealthRequest;
import com.oracle.bmc.loadbalancer.requests.ListLoadBalancersRequest;
import com.oracle.bmc.loadbalancer.responses.CreateBackendResponse;
import com.oracle.bmc.loadbalancer.responses.CreateLoadBalancerResponse;
import com.oracle.bmc.loadbalancer.responses.GetLoadBalancerHealthResponse;
import com.oracle.bmc.loadbalancer.responses.ListLoadBalancersResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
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
 * OCI Flexible Load Balancer (L7 HTTP/HTTPS 弹性负载均衡器) 管理服务：
 * - 查询租户当前区域的所有 Flexible LB、公私网 IP、健康检查状态、监听器和后端集
 * - 一键创建 Always Free 10 Mbps 弹性负载均衡器（自动附带默认后端集与 HTTP 监听器）
 * - 支持向后端集动态增删后端服务器及删除负载均衡器
 */
@Slf4j
@Service
public class OciLoadBalancerService {

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, LoadBalancer> lbClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory;

    @Autowired
    public OciLoadBalancerService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> LoadBalancerClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> VirtualNetworkClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciLoadBalancerService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, LoadBalancer> lbClientFactory,
            Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.lbClientFactory = lbClientFactory;
        this.vcnClientFactory = vcnClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        LoadBalancer lbClient = null;
        VirtualNetwork vcnClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            lbClient = lbClientFactory.apply(provider);
            vcnClient = vcnClientFactory.apply(provider);

            List<String> warnings = new ArrayList<>();
            List<com.oracle.bmc.loadbalancer.model.LoadBalancer> rawList = listAllLoadBalancers(lbClient, tenancyId);

            List<Map<String, Object>> items = new ArrayList<>();
            int activeCount = 0;
            int freeTierCount = 0;
            int healthyCount = 0;

            for (com.oracle.bmc.loadbalancer.model.LoadBalancer lb : rawList) {
                String state = lb.getLifecycleState() != null ? lb.getLifecycleState().getValue() : "UNKNOWN";
                if ("DELETED".equalsIgnoreCase(state)) {
                    continue;
                }
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    activeCount++;
                }

                String healthStatus = "UNKNOWN";
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    try {
                        GetLoadBalancerHealthResponse hr = lbClient.getLoadBalancerHealth(
                                GetLoadBalancerHealthRequest.builder().loadBalancerId(lb.getId()).build());
                        LoadBalancerHealth health = hr != null ? hr.getLoadBalancerHealth() : null;
                        if (health != null && health.getStatus() != null) {
                            healthStatus = health.getStatus().getValue();
                        }
                    } catch (Exception e) {
                        log.debug("获取 LB 健康状态失败 id={}: {}", lb.getId(), e.getMessage());
                    }
                }
                if ("OK".equalsIgnoreCase(healthStatus)) {
                    healthyCount++;
                }

                boolean freeEligible = isAlwaysFreeShape(lb);
                if (freeEligible) {
                    freeTierCount++;
                }

                items.add(mapLoadBalancer(lb, healthStatus, freeEligible));
            }

            List<Map<String, Object>> candidateSubnets = new ArrayList<>();
            try {
                candidateSubnets = listCandidateSubnets(vcnClient, tenancyId);
            } catch (Exception e) {
                log.warn("拉取当前区域子网列表失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("拉取子网列表失败，创建 LB 时仍可手动填写子网 OCID：" + e.getMessage());
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("region", tenant.getRegion());
            result.put("totalCount", items.size());
            result.put("activeCount", activeCount);
            result.put("healthyCount", healthyCount);
            result.put("freeTierCount", freeTierCount);
            result.put("loadBalancers", items);
            result.put("candidateSubnets", candidateSubnets);
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(vcnClient);
            closeQuietly(lbClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> createLoadBalancer(
            Long tenantId,
            String displayName,
            List<String> subnetIds,
            Boolean isPrivate,
            Integer minBandwidthMbps,
            Integer maxBandwidthMbps,
            Integer listenerPort,
            String listenerProtocol,
            String backendIp,
            Integer backendPort,
            String healthCheckPath) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String trimmedName = StringUtils.trimToNull(displayName);
        if (trimmedName == null) {
            throw new IllegalArgumentException("负载均衡器名称不能为空");
        }
        List<String> cleanedSubnets = cleanOcids(subnetIds);
        if (cleanedSubnets.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个子网 OCID");
        }

        int minBw = minBandwidthMbps != null ? minBandwidthMbps : 10;
        int maxBw = maxBandwidthMbps != null ? maxBandwidthMbps : 10;
        if (minBw < 10 || maxBw > 8000 || minBw > maxBw) {
            throw new IllegalArgumentException("Flexible LB 带宽范围必须在 10-8000 Mbps 之间（Always Free 固定为 10-10 Mbps）");
        }

        int lPort = listenerPort != null ? listenerPort : 80;
        if (lPort < 1 || lPort > 65535) {
            throw new IllegalArgumentException("监听端口必须在 1-65535 之间");
        }
        String proto = StringUtils.defaultIfBlank(listenerProtocol, "HTTP").trim().toUpperCase(Locale.ROOT);
        if (!"HTTP".equals(proto) && !"TCP".equals(proto) && !"HTTP2".equals(proto)) {
            throw new IllegalArgumentException("监听器协议仅支持 HTTP / HTTP2 / TCP");
        }

        String defaultBsName = "default_bs";
        String hcPath = StringUtils.defaultIfBlank(healthCheckPath, "/").trim();
        int hcPort = backendPort != null && backendPort >= 1 && backendPort <= 65535 ? backendPort : lPort;

        HealthCheckerDetails.Builder hcBuilder = HealthCheckerDetails.builder()
                .protocol("TCP".equals(proto) ? "TCP" : "HTTP")
                .port(hcPort)
                .intervalInMillis(10000)
                .timeoutInMillis(3000)
                .retries(3);
        if (!"TCP".equals(proto)) {
            hcBuilder.urlPath(hcPath.startsWith("/") ? hcPath : "/" + hcPath)
                    .returnCode(200);
        }

        List<BackendDetails> initialBackends = new ArrayList<>();
        String trimmedBackendIp = StringUtils.trimToNull(backendIp);
        if (trimmedBackendIp != null) {
            if (!OciNetworkPathService.isValidIpAddress(trimmedBackendIp)) {
                throw new IllegalArgumentException("初始后端 IP 地址格式不正确");
            }
            initialBackends.add(BackendDetails.builder()
                    .ipAddress(trimmedBackendIp)
                    .port(hcPort)
                    .weight(1)
                    .build());
        }

        BackendSetDetails bsDetails = BackendSetDetails.builder()
                .policy("ROUND_ROBIN")
                .healthChecker(hcBuilder.build())
                .backends(initialBackends)
                .build();

        ListenerDetails listenerDetails = ListenerDetails.builder()
                .defaultBackendSetName(defaultBsName)
                .port(lPort)
                .protocol(proto)
                .build();

        CreateLoadBalancerDetails details = CreateLoadBalancerDetails.builder()
                .compartmentId(tenancyId)
                .displayName(trimmedName)
                .shapeName("flexible")
                .shapeDetails(ShapeDetails.builder()
                        .minimumBandwidthInMbps(minBw)
                        .maximumBandwidthInMbps(maxBw)
                        .build())
                .isPrivate(Boolean.TRUE.equals(isPrivate))
                .subnetIds(cleanedSubnets)
                .backendSets(Collections.singletonMap(defaultBsName, bsDetails))
                .listeners(Collections.singletonMap("listener_" + lPort, listenerDetails))
                .build();

        return withLbClient(tenant, client -> {
            CreateLoadBalancerResponse resp = client.createLoadBalancer(
                    CreateLoadBalancerRequest.builder()
                            .createLoadBalancerDetails(details)
                            .build());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("displayName", trimmedName);
            out.put("workRequestId", resp != null ? resp.getOpcWorkRequestId() : null);
            out.put("minBandwidthMbps", minBw);
            out.put("maxBandwidthMbps", maxBw);
            out.put("isAlwaysFreeShape", minBw == 10 && maxBw == 10);
            return out;
        });
    }

    public Map<String, Object> addBackend(
            Long tenantId,
            String loadBalancerId,
            String backendSetName,
            String ipAddress,
            Integer port,
            Integer weight) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String lbId = requireText(loadBalancerId, "loadBalancerId 不能为空");
        String bsName = requireText(backendSetName, "backendSetName 不能为空");
        String ip = requireText(ipAddress, "后端服务器 IP 不能为空");
        if (!OciNetworkPathService.isValidIpAddress(ip)) {
            throw new IllegalArgumentException("后端服务器 IP 格式不正确");
        }
        if (port == null || port < 1 || port > 65535) {
            throw new IllegalArgumentException("后端端口必须在 1-65535 之间");
        }
        int resolvedWeight = weight != null && weight >= 1 && weight <= 100 ? weight : 1;

        return withLbClient(tenant, client -> {
            CreateBackendResponse resp = client.createBackend(
                    CreateBackendRequest.builder()
                            .loadBalancerId(lbId)
                            .backendSetName(bsName)
                            .createBackendDetails(CreateBackendDetails.builder()
                                    .ipAddress(ip)
                                    .port(port)
                                    .weight(resolvedWeight)
                                    .build())
                            .build());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("backendName", ip + ":" + port);
            out.put("workRequestId", resp != null ? resp.getOpcWorkRequestId() : null);
            return out;
        });
    }

    public void removeBackend(Long tenantId, String loadBalancerId, String backendSetName, String backendName) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String lbId = requireText(loadBalancerId, "loadBalancerId 不能为空");
        String bsName = requireText(backendSetName, "backendSetName 不能为空");
        String bName = requireText(backendName, "backendName 不能为空（格式 IP:Port）");

        withLbClient(tenant, client -> {
            client.deleteBackend(DeleteBackendRequest.builder()
                    .loadBalancerId(lbId)
                    .backendSetName(bsName)
                    .backendName(bName)
                    .build());
            return null;
        });
    }

    public void deleteLoadBalancer(Long tenantId, String loadBalancerId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String lbId = requireText(loadBalancerId, "loadBalancerId 不能为空");
        withLbClient(tenant, client -> {
            client.deleteLoadBalancer(DeleteLoadBalancerRequest.builder()
                    .loadBalancerId(lbId)
                    .build());
            return null;
        });
    }

    private List<com.oracle.bmc.loadbalancer.model.LoadBalancer> listAllLoadBalancers(
            LoadBalancer client,
            String tenancyId) {
        List<com.oracle.bmc.loadbalancer.model.LoadBalancer> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListLoadBalancersResponse resp = client.listLoadBalancers(
                    ListLoadBalancersRequest.builder()
                            .compartmentId(tenancyId)
                            .limit(50L)
                            .page(page)
                            .build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
            guard++;
        } while (StringUtils.isNotBlank(page) && guard < 10);
        return all;
    }

    private List<Map<String, Object>> listCandidateSubnets(VirtualNetwork vcnClient, String tenancyId) {
        List<Map<String, Object>> subnets = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListSubnetsResponse resp = vcnClient.listSubnets(
                    ListSubnetsRequest.builder()
                            .compartmentId(tenancyId)
                            .limit(50)
                            .page(page)
                            .build());
            if (resp != null && resp.getItems() != null) {
                for (Subnet s : resp.getItems()) {
                    if (s.getLifecycleState() == Subnet.LifecycleState.Terminated
                            || s.getLifecycleState() == Subnet.LifecycleState.Terminating) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", s.getId());
                    row.put("displayName", StringUtils.defaultIfBlank(s.getDisplayName(), s.getCidrBlock()));
                    row.put("cidrBlock", StringUtils.defaultString(s.getCidrBlock()));
                    row.put("isPublic", !Boolean.TRUE.equals(s.getProhibitPublicIpOnVnic()));
                    subnets.add(row);
                }
            }
            page = resp != null ? resp.getOpcNextPage() : null;
            guard++;
        } while (StringUtils.isNotBlank(page) && guard < 5);
        return subnets;
    }

    private Map<String, Object> mapLoadBalancer(
            com.oracle.bmc.loadbalancer.model.LoadBalancer lb,
            String healthStatus,
            boolean freeEligible) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", lb.getId());
        out.put("displayName", StringUtils.defaultString(lb.getDisplayName()));
        out.put("lifecycleState", lb.getLifecycleState() != null ? lb.getLifecycleState().getValue() : "UNKNOWN");
        out.put("healthStatus", healthStatus);
        out.put("shapeName", StringUtils.defaultString(lb.getShapeName()));
        out.put("isPrivate", Boolean.TRUE.equals(lb.getIsPrivate()));
        out.put("isFreeTierEligible", freeEligible);
        if (lb.getShapeDetails() != null) {
            out.put("minBandwidthMbps", lb.getShapeDetails().getMinimumBandwidthInMbps());
            out.put("maxBandwidthMbps", lb.getShapeDetails().getMaximumBandwidthInMbps());
        } else {
            out.put("minBandwidthMbps", null);
            out.put("maxBandwidthMbps", null);
        }

        List<Map<String, Object>> ips = new ArrayList<>();
        if (lb.getIpAddresses() != null) {
            for (IpAddress ip : lb.getIpAddresses()) {
                Map<String, Object> ipMap = new LinkedHashMap<>();
                ipMap.put("ipAddress", ip.getIpAddress());
                ipMap.put("isPublic", Boolean.TRUE.equals(ip.getIsPublic()));
                ips.add(ipMap);
            }
        }
        out.put("ipAddresses", ips);
        out.put("subnetIds", lb.getSubnetIds() != null ? lb.getSubnetIds() : Collections.<String>emptyList());

        List<Map<String, Object>> listeners = new ArrayList<>();
        if (lb.getListeners() != null) {
            for (Listener l : lb.getListeners().values()) {
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("name", l.getName());
                lm.put("port", l.getPort());
                lm.put("protocol", l.getProtocol());
                lm.put("defaultBackendSetName", l.getDefaultBackendSetName());
                listeners.add(lm);
            }
        }
        out.put("listeners", listeners);

        List<Map<String, Object>> backendSets = new ArrayList<>();
        if (lb.getBackendSets() != null) {
            for (BackendSet bs : lb.getBackendSets().values()) {
                Map<String, Object> bsm = new LinkedHashMap<>();
                bsm.put("name", bs.getName());
                bsm.put("policy", bs.getPolicy());
                HealthChecker hc = bs.getHealthChecker();
                if (hc != null) {
                    bsm.put("healthProtocol", hc.getProtocol());
                    bsm.put("healthPort", hc.getPort());
                    bsm.put("healthUrlPath", hc.getUrlPath());
                }
                List<Map<String, Object>> backends = new ArrayList<>();
                if (bs.getBackends() != null) {
                    for (Backend b : bs.getBackends()) {
                        Map<String, Object> bm = new LinkedHashMap<>();
                        bm.put("name", b.getName());
                        bm.put("ipAddress", b.getIpAddress());
                        bm.put("port", b.getPort());
                        bm.put("weight", b.getWeight());
                        bm.put("offline", Boolean.TRUE.equals(b.getOffline()));
                        bm.put("drain", Boolean.TRUE.equals(b.getDrain()));
                        backends.add(bm);
                    }
                }
                bsm.put("backends", backends);
                backendSets.add(bsm);
            }
        }
        out.put("backendSets", backendSets);
        out.put("timeCreated", formatDate(lb.getTimeCreated()));
        return out;
    }

    static boolean isAlwaysFreeShape(com.oracle.bmc.loadbalancer.model.LoadBalancer lb) {
        if (lb == null || lb.getShapeName() == null) return false;
        if (!"flexible".equalsIgnoreCase(lb.getShapeName())) return false;
        ShapeDetails sd = lb.getShapeDetails();
        return sd != null
                && Integer.valueOf(10).equals(sd.getMinimumBandwidthInMbps())
                && Integer.valueOf(10).equals(sd.getMaximumBandwidthInMbps());
    }

    private static List<String> cleanOcids(List<String> input) {
        if (input == null || input.isEmpty()) return new ArrayList<>();
        Set<String> set = new LinkedHashSet<>();
        for (String id : input) {
            String trimmed = StringUtils.trimToNull(id);
            if (trimmed != null) {
                if (!trimmed.startsWith("ocid1.")) {
                    throw new IllegalArgumentException("无效的子网 OCID：" + trimmed);
                }
                set.add(trimmed);
            }
        }
        return new ArrayList<>(set);
    }

    private static String requireText(String val, String msg) {
        String trimmed = StringUtils.trimToNull(val);
        if (trimmed == null) throw new IllegalArgumentException(msg);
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

    private <T> T withLbClient(Tenant tenant, Function<LoadBalancer, T> action) {
        TenantProxyBinder.applyForTenant(tenant);
        LoadBalancer client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = lbClientFactory.apply(provider);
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
