package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.CreateInternetGatewayDetails;
import com.oracle.bmc.core.model.CreateNatGatewayDetails;
import com.oracle.bmc.core.model.CreatePublicIpDetails;
import com.oracle.bmc.core.model.CreateSubnetDetails;
import com.oracle.bmc.core.model.CreateVcnDetails;
import com.oracle.bmc.core.model.DhcpDnsOption;
import com.oracle.bmc.core.model.DhcpOption;
import com.oracle.bmc.core.model.DhcpOptions;
import com.oracle.bmc.core.model.DhcpSearchDomainOption;
import com.oracle.bmc.core.model.EgressSecurityRule;
import com.oracle.bmc.core.model.IcmpOptions;
import com.oracle.bmc.core.model.IngressSecurityRule;
import com.oracle.bmc.core.model.InternetGateway;
import com.oracle.bmc.core.model.NatGateway;
import com.oracle.bmc.core.model.NetworkSecurityGroup;
import com.oracle.bmc.core.model.PortRange;
import com.oracle.bmc.core.model.PublicIp;
import com.oracle.bmc.core.model.RouteRule;
import com.oracle.bmc.core.model.RouteTable;
import com.oracle.bmc.core.model.SecurityList;
import com.oracle.bmc.core.model.SecurityRule;
import com.oracle.bmc.core.model.ServiceGateway;
import com.oracle.bmc.core.model.ServiceIdResponseDetails;
import com.oracle.bmc.core.model.Subnet;
import com.oracle.bmc.core.model.TcpOptions;
import com.oracle.bmc.core.model.UdpOptions;
import com.oracle.bmc.core.model.UpdateInternetGatewayDetails;
import com.oracle.bmc.core.model.UpdatePublicIpDetails;
import com.oracle.bmc.core.model.UpdateRouteTableDetails;
import com.oracle.bmc.core.model.UpdateSecurityListDetails;
import com.oracle.bmc.core.model.Vcn;
import com.oracle.bmc.core.requests.CreateInternetGatewayRequest;
import com.oracle.bmc.core.requests.CreateNatGatewayRequest;
import com.oracle.bmc.core.requests.CreatePublicIpRequest;
import com.oracle.bmc.core.requests.CreateSubnetRequest;
import com.oracle.bmc.core.requests.CreateVcnRequest;
import com.oracle.bmc.core.requests.DeleteInternetGatewayRequest;
import com.oracle.bmc.core.requests.DeleteNatGatewayRequest;
import com.oracle.bmc.core.requests.DeletePublicIpRequest;
import com.oracle.bmc.core.requests.DeleteSubnetRequest;
import com.oracle.bmc.core.requests.DeleteVcnRequest;
import com.oracle.bmc.core.requests.GetRouteTableRequest;
import com.oracle.bmc.core.requests.GetSecurityListRequest;
import com.oracle.bmc.core.requests.GetVcnRequest;
import com.oracle.bmc.core.requests.ListDhcpOptionsRequest;
import com.oracle.bmc.core.requests.ListInternetGatewaysRequest;
import com.oracle.bmc.core.requests.ListNatGatewaysRequest;
import com.oracle.bmc.core.requests.ListNetworkSecurityGroupSecurityRulesRequest;
import com.oracle.bmc.core.requests.ListNetworkSecurityGroupsRequest;
import com.oracle.bmc.core.requests.ListPublicIpsRequest;
import com.oracle.bmc.core.requests.ListRouteTablesRequest;
import com.oracle.bmc.core.requests.ListSecurityListsRequest;
import com.oracle.bmc.core.requests.ListServiceGatewaysRequest;
import com.oracle.bmc.core.requests.ListSubnetsRequest;
import com.oracle.bmc.core.requests.ListVcnsRequest;
import com.oracle.bmc.core.requests.UpdateInternetGatewayRequest;
import com.oracle.bmc.core.requests.UpdatePublicIpRequest;
import com.oracle.bmc.core.requests.UpdateRouteTableRequest;
import com.oracle.bmc.core.requests.UpdateSecurityListRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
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

/**
 * OCI 虚拟云网络 (VCN) 全局控制台服务：
 * 聚合 VCN、子网、路由表、安全列表、互联网/NAT/服务网关、NSG、DHCP 与保留公网 IP，
 * 并提供常用网络资源的创建、更新与删除操作。
 */
@Slf4j
@Service
public class OciNetworkService {

    @Resource
    private TenantRepository tenantRepository;

    public Map<String, Object> getOverview(Long tenantId) {
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "BASIC_READ");
        final boolean canManage = OciPermissions.allows(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String rootCompartmentId = provider.getTenantId();
            List<String> compartmentIds = resolveCompartmentIds(tenant, rootCompartmentId);
            String region = resolveRegionCode(tenant, provider);

            List<Map<String, Object>> vcnItems = new ArrayList<>();
            List<Map<String, Object>> publicIpItems = new ArrayList<>();
            int totalSubnets = 0;
            int totalRouteTables = 0;
            int totalSecurityLists = 0;
            int totalIgws = 0;
            int totalNats = 0;
            int totalSgws = 0;
            int totalNsgs = 0;

            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                Set<String> seenVcnIds = new LinkedHashSet<>();
                for (String compartmentId : compartmentIds) {
                    List<Vcn> vcns = safeListVcns(vcnClient, compartmentId);
                    for (Vcn vcn : vcns) {
                        if (vcn == null || !seenVcnIds.add(vcn.getId())) {
                            continue;
                        }
                        List<Subnet> subnets = safeListSubnets(vcnClient, compartmentId, vcn.getId());
                        List<RouteTable> routeTables = safeListRouteTables(vcnClient, compartmentId, vcn.getId());
                        List<SecurityList> securityLists = safeListSecurityLists(vcnClient, compartmentId, vcn.getId());
                        List<InternetGateway> igws = safeListInternetGateways(vcnClient, compartmentId, vcn.getId());
                        List<NatGateway> nats = safeListNatGateways(vcnClient, compartmentId, vcn.getId());
                        List<ServiceGateway> sgws = safeListServiceGateways(vcnClient, compartmentId, vcn.getId());
                        List<NetworkSecurityGroup> nsgs = safeListNsgs(vcnClient, compartmentId, vcn.getId());

                        totalSubnets += subnets.size();
                        totalRouteTables += routeTables.size();
                        totalSecurityLists += securityLists.size();
                        totalIgws += igws.size();
                        totalNats += nats.size();
                        totalSgws += sgws.size();
                        totalNsgs += nsgs.size();

                        Map<String, Object> vcnMap = serializeVcn(vcn);
                        vcnMap.put("subnetCount", subnets.size());
                        vcnMap.put("routeTableCount", routeTables.size());
                        vcnMap.put("securityListCount", securityLists.size());
                        vcnMap.put("internetGatewayCount", igws.size());
                        vcnMap.put("natGatewayCount", nats.size());
                        vcnMap.put("serviceGatewayCount", sgws.size());
                        vcnMap.put("gatewayCount", igws.size() + nats.size() + sgws.size());
                        vcnMap.put("nsgCount", nsgs.size());
                        vcnItems.add(vcnMap);
                    }

                    // 区域级保留公网 IP
                    for (PublicIp ip : safeListRegionalPublicIps(vcnClient, compartmentId)) {
                        publicIpItems.add(serializePublicIp(ip));
                    }
                }
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("vcnCount", vcnItems.size());
            summary.put("subnetCount", totalSubnets);
            summary.put("routeTableCount", totalRouteTables);
            summary.put("securityListCount", totalSecurityLists);
            summary.put("internetGatewayCount", totalIgws);
            summary.put("natGatewayCount", totalNats);
            summary.put("serviceGatewayCount", totalSgws);
            summary.put("gatewayCount", totalIgws + totalNats + totalSgws);
            summary.put("nsgCount", totalNsgs);
            summary.put("publicIpCount", publicIpItems.size());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("tenancyName", safeStr(tenant.getTenancyName()));
            result.put("region", region);
            result.put("rootCompartmentId", rootCompartmentId);
            result.put("canManage", canManage);
            result.put("summary", summary);
            result.put("vcns", vcnItems);
            result.put("publicIps", publicIpItems);
            return result;
        });
    }

    public Map<String, Object> getVcnDetail(Long tenantId, String vcnId, String compartmentIdParam) {
        if (StringUtils.isBlank(vcnId)) {
            throw new IllegalArgumentException("vcnId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "BASIC_READ");
        final boolean canManage = OciPermissions.allows(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                Vcn vcn = vcnClient.getVcn(GetVcnRequest.builder().vcnId(vcnId.trim()).build()).getVcn();
                if (vcn == null) {
                    throw new IllegalArgumentException("未找到指定的 VCN");
                }
                String compartmentId = StringUtils.isNotBlank(vcn.getCompartmentId())
                        ? vcn.getCompartmentId()
                        : (StringUtils.isNotBlank(compartmentIdParam) ? compartmentIdParam.trim() : provider.getTenantId());

                List<Subnet> subnets = safeListSubnets(vcnClient, compartmentId, vcn.getId());
                List<RouteTable> routeTables = safeListRouteTables(vcnClient, compartmentId, vcn.getId());
                List<SecurityList> securityLists = safeListSecurityLists(vcnClient, compartmentId, vcn.getId());
                List<InternetGateway> igws = safeListInternetGateways(vcnClient, compartmentId, vcn.getId());
                List<NatGateway> nats = safeListNatGateways(vcnClient, compartmentId, vcn.getId());
                List<ServiceGateway> sgws = safeListServiceGateways(vcnClient, compartmentId, vcn.getId());
                List<NetworkSecurityGroup> nsgs = safeListNsgs(vcnClient, compartmentId, vcn.getId());
                List<DhcpOptions> dhcpList = safeListDhcpOptions(vcnClient, compartmentId, vcn.getId());

                // 名称索引，方便子网和路由规则直接展示友好名称
                Map<String, String> routeTableNames = new HashMap<>();
                for (RouteTable rt : routeTables) {
                    routeTableNames.put(rt.getId(), safeStr(rt.getDisplayName()));
                }
                Map<String, String> secListNames = new HashMap<>();
                for (SecurityList sl : securityLists) {
                    secListNames.put(sl.getId(), safeStr(sl.getDisplayName()));
                }
                Map<String, String[]> entityLookup = new HashMap<>();
                for (InternetGateway igw : igws) {
                    entityLookup.put(igw.getId(), new String[]{"IGW", safeStr(igw.getDisplayName())});
                }
                for (NatGateway nat : nats) {
                    entityLookup.put(nat.getId(), new String[]{"NAT", safeStr(nat.getDisplayName())});
                }
                for (ServiceGateway sgw : sgws) {
                    entityLookup.put(sgw.getId(), new String[]{"SGW", safeStr(sgw.getDisplayName())});
                }

                List<Map<String, Object>> subnetRows = new ArrayList<>();
                for (Subnet sub : subnets) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    boolean isPrivate = Boolean.TRUE.equals(sub.getProhibitPublicIpOnVnic());
                    m.put("id", safeStr(sub.getId()));
                    m.put("displayName", safeStr(sub.getDisplayName()));
                    m.put("compartmentId", safeStr(sub.getCompartmentId()));
                    m.put("vcnId", safeStr(sub.getVcnId()));
                    m.put("cidrBlock", safeStr(sub.getCidrBlock()));
                    m.put("ipv6CidrBlock", safeStr(sub.getIpv6CidrBlock()));
                    m.put("ipv6CidrBlocks", sub.getIpv6CidrBlocks() != null ? sub.getIpv6CidrBlocks() : Collections.emptyList());
                    m.put("availabilityDomain", safeStr(sub.getAvailabilityDomain()));
                    m.put("accessType", isPrivate ? "PRIVATE" : "PUBLIC");
                    m.put("prohibitPublicIpOnVnic", isPrivate);
                    m.put("prohibitInternetIngress", Boolean.TRUE.equals(sub.getProhibitInternetIngress()));
                    m.put("routeTableId", safeStr(sub.getRouteTableId()));
                    m.put("routeTableName", routeTableNames.getOrDefault(sub.getRouteTableId(), ""));
                    List<String> slIds = sub.getSecurityListIds() != null ? sub.getSecurityListIds() : Collections.emptyList();
                    List<String> slNames = new ArrayList<>();
                    for (String slId : slIds) {
                        slNames.add(secListNames.getOrDefault(slId, slId));
                    }
                    m.put("securityListIds", slIds);
                    m.put("securityListNames", slNames);
                    m.put("dhcpOptionsId", safeStr(sub.getDhcpOptionsId()));
                    m.put("dnsLabel", safeStr(sub.getDnsLabel()));
                    m.put("subnetDomainName", safeStr(sub.getSubnetDomainName()));
                    m.put("virtualRouterIp", safeStr(sub.getVirtualRouterIp()));
                    m.put("lifecycleState", sub.getLifecycleState() != null ? sub.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(sub.getTimeCreated()));
                    subnetRows.add(m);
                }

                List<Map<String, Object>> routeTableRows = new ArrayList<>();
                for (RouteTable rt : routeTables) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(rt.getId()));
                    m.put("displayName", safeStr(rt.getDisplayName()));
                    m.put("compartmentId", safeStr(rt.getCompartmentId()));
                    m.put("isDefault", rt.getId().equals(vcn.getDefaultRouteTableId()));
                    m.put("lifecycleState", rt.getLifecycleState() != null ? rt.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(rt.getTimeCreated()));
                    List<Map<String, Object>> rules = new ArrayList<>();
                    if (rt.getRouteRules() != null) {
                        for (int i = 0; i < rt.getRouteRules().size(); i++) {
                            RouteRule rr = rt.getRouteRules().get(i);
                            Map<String, Object> rm = new LinkedHashMap<>();
                            String targetId = safeStr(rr.getNetworkEntityId());
                            String[] info = entityLookup.get(targetId);
                            String entityType = info != null ? info[0] : inferEntityType(targetId);
                            String entityName = info != null ? info[1] : "";
                            rm.put("index", i);
                            rm.put("destination", safeStr(rr.getDestination()));
                            rm.put("destinationType", rr.getDestinationType() != null ? rr.getDestinationType().getValue() : "CIDR_BLOCK");
                            rm.put("networkEntityId", targetId);
                            rm.put("networkEntityType", entityType);
                            rm.put("networkEntityName", entityName);
                            rm.put("description", safeStr(rr.getDescription()));
                            rules.add(rm);
                        }
                    }
                    m.put("routeRules", rules);
                    routeTableRows.add(m);
                }

                List<Map<String, Object>> securityListRows = new ArrayList<>();
                for (SecurityList sl : securityLists) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(sl.getId()));
                    m.put("displayName", safeStr(sl.getDisplayName()));
                    m.put("compartmentId", safeStr(sl.getCompartmentId()));
                    m.put("isDefault", sl.getId().equals(vcn.getDefaultSecurityListId()));
                    m.put("lifecycleState", sl.getLifecycleState() != null ? sl.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(sl.getTimeCreated()));

                    List<Map<String, Object>> ingressRows = new ArrayList<>();
                    if (sl.getIngressSecurityRules() != null) {
                        for (int i = 0; i < sl.getIngressSecurityRules().size(); i++) {
                            IngressSecurityRule r = sl.getIngressSecurityRules().get(i);
                            ingressRows.add(serializeIngressRule(i, r));
                        }
                    }
                    List<Map<String, Object>> egressRows = new ArrayList<>();
                    if (sl.getEgressSecurityRules() != null) {
                        for (int i = 0; i < sl.getEgressSecurityRules().size(); i++) {
                            EgressSecurityRule r = sl.getEgressSecurityRules().get(i);
                            egressRows.add(serializeEgressRule(i, r));
                        }
                    }
                    m.put("ingressSecurityRules", ingressRows);
                    m.put("egressSecurityRules", egressRows);
                    securityListRows.add(m);
                }

                List<Map<String, Object>> igwRows = new ArrayList<>();
                for (InternetGateway igw : igws) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(igw.getId()));
                    m.put("displayName", safeStr(igw.getDisplayName()));
                    m.put("isEnabled", Boolean.TRUE.equals(igw.getIsEnabled()));
                    m.put("lifecycleState", igw.getLifecycleState() != null ? igw.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(igw.getTimeCreated()));
                    igwRows.add(m);
                }

                List<Map<String, Object>> natRows = new ArrayList<>();
                for (NatGateway nat : nats) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(nat.getId()));
                    m.put("displayName", safeStr(nat.getDisplayName()));
                    m.put("natIp", safeStr(nat.getNatIp()));
                    m.put("blockTraffic", Boolean.TRUE.equals(nat.getBlockTraffic()));
                    m.put("lifecycleState", nat.getLifecycleState() != null ? nat.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(nat.getTimeCreated()));
                    natRows.add(m);
                }

                List<Map<String, Object>> sgwRows = new ArrayList<>();
                for (ServiceGateway sgw : sgws) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(sgw.getId()));
                    m.put("displayName", safeStr(sgw.getDisplayName()));
                    m.put("blockTraffic", Boolean.TRUE.equals(sgw.getBlockTraffic()));
                    List<String> svcs = new ArrayList<>();
                    if (sgw.getServices() != null) {
                        for (ServiceIdResponseDetails s : sgw.getServices()) {
                            if (s != null && StringUtils.isNotBlank(s.getServiceName())) {
                                svcs.add(s.getServiceName());
                            }
                        }
                    }
                    m.put("services", svcs);
                    m.put("lifecycleState", sgw.getLifecycleState() != null ? sgw.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(sgw.getTimeCreated()));
                    sgwRows.add(m);
                }

                List<Map<String, Object>> nsgRows = new ArrayList<>();
                for (NetworkSecurityGroup nsg : nsgs) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(nsg.getId()));
                    m.put("displayName", safeStr(nsg.getDisplayName()));
                    m.put("lifecycleState", nsg.getLifecycleState() != null ? nsg.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(nsg.getTimeCreated()));
                    List<Map<String, Object>> nsgRuleList = new ArrayList<>();
                    try {
                        List<SecurityRule> rules = vcnClient.listNetworkSecurityGroupSecurityRules(
                                ListNetworkSecurityGroupSecurityRulesRequest.builder()
                                        .networkSecurityGroupId(nsg.getId())
                                        .build()
                        ).getItems();
                        if (rules != null) {
                            for (SecurityRule sr : rules) {
                                Map<String, Object> r = new LinkedHashMap<>();
                                r.put("id", safeStr(sr.getId()));
                                r.put("direction", sr.getDirection() != null ? sr.getDirection().getValue() : "");
                                r.put("protocol", safeStr(sr.getProtocol()));
                                r.put("protocolLabel", protocolLabel(sr.getProtocol()));
                                r.put("source", safeStr(sr.getSource()));
                                r.put("destination", safeStr(sr.getDestination()));
                                r.put("isStateless", Boolean.TRUE.equals(sr.getIsStateless()));
                                r.put("portRange", formatPortRange(sr.getTcpOptions(), sr.getUdpOptions()));
                                r.put("icmpInfo", formatIcmp(sr.getIcmpOptions()));
                                r.put("description", safeStr(sr.getDescription()));
                                nsgRuleList.add(r);
                            }
                        }
                    } catch (Exception e) {
                        log.debug("listNetworkSecurityGroupSecurityRules failed for {}: {}", nsg.getId(), e.getMessage());
                    }
                    m.put("ruleCount", nsgRuleList.size());
                    m.put("rules", nsgRuleList);
                    nsgRows.add(m);
                }

                List<Map<String, Object>> dhcpRows = new ArrayList<>();
                for (DhcpOptions opt : dhcpList) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", safeStr(opt.getId()));
                    m.put("displayName", safeStr(opt.getDisplayName()));
                    m.put("isDefault", opt.getId().equals(vcn.getDefaultDhcpOptionsId()));
                    m.put("lifecycleState", opt.getLifecycleState() != null ? opt.getLifecycleState().getValue() : "");
                    m.put("timeCreated", formatDate(opt.getTimeCreated()));
                    List<String> summaries = new ArrayList<>();
                    if (opt.getOptions() != null) {
                        for (DhcpOption item : opt.getOptions()) {
                            if (item instanceof DhcpDnsOption) {
                                DhcpDnsOption dns = (DhcpDnsOption) item;
                                String typeStr = dns.getServerType() != null ? dns.getServerType().getValue() : "DNS";
                                if (dns.getCustomDnsServers() != null && !dns.getCustomDnsServers().isEmpty()) {
                                    summaries.add(typeStr + ": " + String.join(", ", dns.getCustomDnsServers()));
                                } else {
                                    summaries.add("DNS (" + typeStr + ")");
                                }
                            } else if (item instanceof DhcpSearchDomainOption) {
                                DhcpSearchDomainOption sd = (DhcpSearchDomainOption) item;
                                if (sd.getSearchDomainNames() != null && !sd.getSearchDomainNames().isEmpty()) {
                                    summaries.add("Search Domain: " + String.join(", ", sd.getSearchDomainNames()));
                                }
                            }
                        }
                    }
                    m.put("options", summaries);
                    dhcpRows.add(m);
                }

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("canManage", canManage);
                result.put("vcn", serializeVcn(vcn));
                result.put("subnets", subnetRows);
                result.put("routeTables", routeTableRows);
                result.put("securityLists", securityListRows);
                result.put("internetGateways", igwRows);
                result.put("natGateways", natRows);
                result.put("serviceGateways", sgwRows);
                result.put("nsgs", nsgRows);
                result.put("dhcpOptions", dhcpRows);
                return result;
            }
        });
    }

    public Map<String, Object> createVcn(Long tenantId, String displayName, String cidrBlock, String dnsLabel,
                                         boolean isIpv6Enabled, boolean quickSetup) {
        if (StringUtils.isBlank(displayName)) {
            throw new IllegalArgumentException("请输入 VCN 名称");
        }
        String cidr = StringUtils.isBlank(cidrBlock) ? "10.0.0.0/16" : cidrBlock.trim();
        validateCidr(cidr, "VCN CIDR");
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                CreateVcnDetails.Builder builder = CreateVcnDetails.builder()
                        .compartmentId(compartmentId)
                        .displayName(displayName.trim())
                        .cidrBlocks(Collections.singletonList(cidr))
                        .isIpv6Enabled(isIpv6Enabled);
                if (StringUtils.isNotBlank(dnsLabel)) {
                    builder.dnsLabel(dnsLabel.trim());
                }
                Vcn created = vcnClient.createVcn(CreateVcnRequest.builder()
                        .createVcnDetails(builder.build())
                        .build()).getVcn();
                if (quickSetup && created != null) {
                    try {
                        InternetGateway igw = vcnClient.createInternetGateway(CreateInternetGatewayRequest.builder()
                                .createInternetGatewayDetails(CreateInternetGatewayDetails.builder()
                                        .compartmentId(compartmentId)
                                        .vcnId(created.getId())
                                        .displayName(displayName.trim() + "-igw")
                                        .isEnabled(true)
                                        .build())
                                .build()).getInternetGateway();
                        if (igw != null && StringUtils.isNotBlank(created.getDefaultRouteTableId())) {
                            RouteRule defaultRule = RouteRule.builder()
                                    .destination("0.0.0.0/0")
                                    .destinationType(RouteRule.DestinationType.CidrBlock)
                                    .networkEntityId(igw.getId())
                                    .description("Default Internet access")
                                    .build();
                            vcnClient.updateRouteTable(UpdateRouteTableRequest.builder()
                                    .rtId(created.getDefaultRouteTableId())
                                    .updateRouteTableDetails(UpdateRouteTableDetails.builder()
                                            .routeRules(Collections.singletonList(defaultRule))
                                            .build())
                                    .build());
                        }
                        String subnetCidr = deriveDefaultSubnetCidr(cidr);
                        if (StringUtils.isNotBlank(subnetCidr)) {
                            CreateSubnetDetails.Builder subBuilder = CreateSubnetDetails.builder()
                                    .compartmentId(compartmentId)
                                    .vcnId(created.getId())
                                    .displayName(displayName.trim() + "-public-subnet")
                                    .cidrBlock(subnetCidr)
                                    .prohibitPublicIpOnVnic(false);
                            if (StringUtils.isNotBlank(created.getDefaultRouteTableId())) {
                                subBuilder.routeTableId(created.getDefaultRouteTableId());
                            }
                            if (StringUtils.isNotBlank(created.getDefaultSecurityListId())) {
                                subBuilder.securityListIds(Collections.singletonList(created.getDefaultSecurityListId()));
                            }
                            vcnClient.createSubnet(CreateSubnetRequest.builder()
                                    .createSubnetDetails(subBuilder.build())
                                    .build());
                        }
                    } catch (Exception e) {
                        log.warn("VCN quickSetup partial warning for {}: {}", created.getId(), e.getMessage());
                    }
                }
                return serializeVcn(created);
            }
        });
    }

    public void deleteVcn(Long tenantId, String vcnId) {
        if (StringUtils.isBlank(vcnId)) {
            throw new IllegalArgumentException("vcnId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                vcnClient.deleteVcn(DeleteVcnRequest.builder().vcnId(vcnId.trim()).build());
                return null;
            }
        });
    }

    public Map<String, Object> createSubnet(Long tenantId, String vcnId, String compartmentIdParam,
                                            String displayName, String cidrBlock, boolean prohibitPublicIpOnVnic,
                                            String routeTableId, String securityListId, String dnsLabel) {
        if (StringUtils.isBlank(vcnId) || StringUtils.isBlank(displayName)) {
            throw new IllegalArgumentException("VCN ID 与子网名称不能为空");
        }
        validateCidr(cidrBlock, "子网 CIDR");
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = StringUtils.isNotBlank(compartmentIdParam) ? compartmentIdParam.trim() : provider.getTenantId();
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                CreateSubnetDetails.Builder builder = CreateSubnetDetails.builder()
                        .compartmentId(compartmentId)
                        .vcnId(vcnId.trim())
                        .displayName(displayName.trim())
                        .cidrBlock(cidrBlock.trim())
                        .prohibitPublicIpOnVnic(prohibitPublicIpOnVnic)
                        .prohibitInternetIngress(prohibitPublicIpOnVnic);
                if (StringUtils.isNotBlank(routeTableId)) {
                    builder.routeTableId(routeTableId.trim());
                }
                if (StringUtils.isNotBlank(securityListId)) {
                    builder.securityListIds(Collections.singletonList(securityListId.trim()));
                }
                if (StringUtils.isNotBlank(dnsLabel)) {
                    builder.dnsLabel(dnsLabel.trim());
                }
                Subnet sub = vcnClient.createSubnet(CreateSubnetRequest.builder()
                        .createSubnetDetails(builder.build())
                        .build()).getSubnet();
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("id", sub != null ? safeStr(sub.getId()) : "");
                res.put("displayName", sub != null ? safeStr(sub.getDisplayName()) : displayName.trim());
                return res;
            }
        });
    }

    public void deleteSubnet(Long tenantId, String subnetId) {
        if (StringUtils.isBlank(subnetId)) {
            throw new IllegalArgumentException("subnetId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                vcnClient.deleteSubnet(DeleteSubnetRequest.builder().subnetId(subnetId.trim()).build());
                return null;
            }
        });
    }

    public void mutateRouteRule(Long tenantId, String routeTableId, String action, String destination,
                                String destinationType, String networkEntityId, String description, Integer ruleIndex) {
        if (StringUtils.isBlank(routeTableId)) {
            throw new IllegalArgumentException("routeTableId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                RouteTable rt = vcnClient.getRouteTable(GetRouteTableRequest.builder()
                        .rtId(routeTableId.trim()).build()).getRouteTable();
                if (rt == null) {
                    throw new IllegalArgumentException("路由表不存在");
                }
                List<RouteRule> nextRules = rt.getRouteRules() != null
                        ? new ArrayList<>(rt.getRouteRules())
                        : new ArrayList<>();
                if ("delete".equalsIgnoreCase(action)) {
                    if (ruleIndex == null || ruleIndex < 0 || ruleIndex >= nextRules.size()) {
                        throw new IllegalArgumentException("无效的路由规则索引");
                    }
                    nextRules.remove(ruleIndex.intValue());
                } else {
                    if (StringUtils.isBlank(destination) || StringUtils.isBlank(networkEntityId)) {
                        throw new IllegalArgumentException("目标网段与目标网关 OCID 不能为空");
                    }
                    RouteRule.DestinationType dType = "SERVICE_CIDR_BLOCK".equalsIgnoreCase(destinationType)
                            ? RouteRule.DestinationType.ServiceCidrBlock
                            : RouteRule.DestinationType.CidrBlock;
                    RouteRule.Builder rb = RouteRule.builder()
                            .destination(destination.trim())
                            .destinationType(dType)
                            .networkEntityId(networkEntityId.trim());
                    if (StringUtils.isNotBlank(description)) {
                        rb.description(description.trim());
                    }
                    nextRules.add(rb.build());
                }
                vcnClient.updateRouteTable(UpdateRouteTableRequest.builder()
                        .rtId(routeTableId.trim())
                        .updateRouteTableDetails(UpdateRouteTableDetails.builder()
                                .routeRules(nextRules)
                                .build())
                        .build());
                return null;
            }
        });
    }

    public void mutateSecurityListRule(Long tenantId, String securityListId, String direction, String action,
                                       String cidr, String protocol, Integer portMin, Integer portMax,
                                       boolean isStateless, String description, Integer ruleIndex) {
        if (StringUtils.isBlank(securityListId)) {
            throw new IllegalArgumentException("securityListId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                SecurityList sl = vcnClient.getSecurityList(GetSecurityListRequest.builder()
                        .securityListId(securityListId.trim()).build()).getSecurityList();
                if (sl == null) {
                    throw new IllegalArgumentException("安全列表不存在");
                }
                List<IngressSecurityRule> ingress = sl.getIngressSecurityRules() != null
                        ? new ArrayList<>(sl.getIngressSecurityRules())
                        : new ArrayList<>();
                List<EgressSecurityRule> egress = sl.getEgressSecurityRules() != null
                        ? new ArrayList<>(sl.getEgressSecurityRules())
                        : new ArrayList<>();

                boolean isEgress = "egress".equalsIgnoreCase(direction);
                if ("delete".equalsIgnoreCase(action)) {
                    if (isEgress) {
                        if (ruleIndex == null || ruleIndex < 0 || ruleIndex >= egress.size()) {
                            throw new IllegalArgumentException("无效的出站规则索引");
                        }
                        egress.remove(ruleIndex.intValue());
                    } else {
                        if (ruleIndex == null || ruleIndex < 0 || ruleIndex >= ingress.size()) {
                            throw new IllegalArgumentException("无效的入站规则索引");
                        }
                        ingress.remove(ruleIndex.intValue());
                    }
                } else {
                    String normalizedCidr = StringUtils.isBlank(cidr) ? "0.0.0.0/0" : cidr.trim();
                    validateCidr(normalizedCidr, isEgress ? "目标 CIDR" : "源 CIDR");
                    String proto = normalizeProtocol(protocol);
                    PortRange range = buildPortRange(proto, portMin, portMax);
                    if (isEgress) {
                        EgressSecurityRule.Builder eb = EgressSecurityRule.builder()
                                .destination(normalizedCidr)
                                .destinationType(EgressSecurityRule.DestinationType.CidrBlock)
                                .protocol(proto)
                                .isStateless(isStateless);
                        if (range != null && "6".equals(proto)) {
                            eb.tcpOptions(TcpOptions.builder().destinationPortRange(range).build());
                        } else if (range != null && "17".equals(proto)) {
                            eb.udpOptions(UdpOptions.builder().destinationPortRange(range).build());
                        }
                        if (StringUtils.isNotBlank(description)) {
                            eb.description(description.trim());
                        }
                        egress.add(eb.build());
                    } else {
                        IngressSecurityRule.Builder ib = IngressSecurityRule.builder()
                                .source(normalizedCidr)
                                .sourceType(IngressSecurityRule.SourceType.CidrBlock)
                                .protocol(proto)
                                .isStateless(isStateless);
                        if (range != null && "6".equals(proto)) {
                            ib.tcpOptions(TcpOptions.builder().destinationPortRange(range).build());
                        } else if (range != null && "17".equals(proto)) {
                            ib.udpOptions(UdpOptions.builder().destinationPortRange(range).build());
                        }
                        if (StringUtils.isNotBlank(description)) {
                            ib.description(description.trim());
                        }
                        ingress.add(ib.build());
                    }
                }

                vcnClient.updateSecurityList(UpdateSecurityListRequest.builder()
                        .securityListId(securityListId.trim())
                        .updateSecurityListDetails(UpdateSecurityListDetails.builder()
                                .ingressSecurityRules(ingress)
                                .egressSecurityRules(egress)
                                .build())
                        .build());
                return null;
            }
        });
    }

    public void mutateInternetGateway(Long tenantId, String vcnId, String compartmentIdParam,
                                      String gatewayId, String action, String displayName, Boolean isEnabled) {
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = StringUtils.isNotBlank(compartmentIdParam) ? compartmentIdParam.trim() : provider.getTenantId();
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                if ("create".equalsIgnoreCase(action)) {
                    if (StringUtils.isBlank(vcnId)) {
                        throw new IllegalArgumentException("vcnId 不能为空");
                    }
                    vcnClient.createInternetGateway(CreateInternetGatewayRequest.builder()
                            .createInternetGatewayDetails(CreateInternetGatewayDetails.builder()
                                    .compartmentId(compartmentId)
                                    .vcnId(vcnId.trim())
                                    .displayName(StringUtils.isNotBlank(displayName) ? displayName.trim() : "igw-" + System.currentTimeMillis())
                                    .isEnabled(isEnabled == null || isEnabled)
                                    .build())
                            .build());
                } else if ("toggle".equalsIgnoreCase(action)) {
                    if (StringUtils.isBlank(gatewayId) || isEnabled == null) {
                        throw new IllegalArgumentException("gatewayId 与 isEnabled 不能为空");
                    }
                    vcnClient.updateInternetGateway(UpdateInternetGatewayRequest.builder()
                            .igId(gatewayId.trim())
                            .updateInternetGatewayDetails(UpdateInternetGatewayDetails.builder()
                                    .isEnabled(isEnabled)
                                    .build())
                            .build());
                } else if ("delete".equalsIgnoreCase(action)) {
                    if (StringUtils.isBlank(gatewayId)) {
                        throw new IllegalArgumentException("gatewayId 不能为空");
                    }
                    vcnClient.deleteInternetGateway(DeleteInternetGatewayRequest.builder()
                            .igId(gatewayId.trim())
                            .build());
                } else {
                    throw new IllegalArgumentException("不支持的操作: " + action);
                }
                return null;
            }
        });
    }

    public void mutateNatGateway(Long tenantId, String vcnId, String compartmentIdParam,
                                 String gatewayId, String action, String displayName) {
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = StringUtils.isNotBlank(compartmentIdParam) ? compartmentIdParam.trim() : provider.getTenantId();
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                if ("create".equalsIgnoreCase(action)) {
                    if (StringUtils.isBlank(vcnId)) {
                        throw new IllegalArgumentException("vcnId 不能为空");
                    }
                    vcnClient.createNatGateway(CreateNatGatewayRequest.builder()
                            .createNatGatewayDetails(CreateNatGatewayDetails.builder()
                                    .compartmentId(compartmentId)
                                    .vcnId(vcnId.trim())
                                    .displayName(StringUtils.isNotBlank(displayName) ? displayName.trim() : "nat-" + System.currentTimeMillis())
                                    .build())
                            .build());
                } else if ("delete".equalsIgnoreCase(action)) {
                    if (StringUtils.isBlank(gatewayId)) {
                        throw new IllegalArgumentException("gatewayId 不能为空");
                    }
                    vcnClient.deleteNatGateway(DeleteNatGatewayRequest.builder()
                            .natGatewayId(gatewayId.trim())
                            .build());
                } else {
                    throw new IllegalArgumentException("不支持的操作: " + action);
                }
                return null;
            }
        });
    }

    public Map<String, Object> createReservedPublicIp(Long tenantId, String compartmentIdParam,
                                                      String displayName, String privateIpId) {
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = StringUtils.isNotBlank(compartmentIdParam)
                    ? compartmentIdParam.trim()
                    : provider.getTenantId();
            CreatePublicIpDetails.Builder details = CreatePublicIpDetails.builder()
                    .compartmentId(compartmentId)
                    .lifetime(CreatePublicIpDetails.Lifetime.Reserved)
                    .displayName(StringUtils.isNotBlank(displayName)
                            ? displayName.trim()
                            : "reserved-ip-" + System.currentTimeMillis());
            if (StringUtils.isNotBlank(privateIpId)) {
                details.privateIpId(privateIpId.trim());
            }
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                PublicIp created = vcnClient.createPublicIp(CreatePublicIpRequest.builder()
                        .createPublicIpDetails(details.build())
                        .build()).getPublicIp();
                return serializePublicIp(created);
            }
        });
    }

    public Map<String, Object> updateReservedPublicIp(Long tenantId, String publicIpId,
                                                      String displayName, String privateIpId, boolean unassign) {
        if (StringUtils.isBlank(publicIpId)) {
            throw new IllegalArgumentException("publicIpId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            UpdatePublicIpDetails.Builder details = UpdatePublicIpDetails.builder();
            boolean changed = false;
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
                changed = true;
            }
            if (unassign) {
                details.privateIpId("");
                changed = true;
            } else if (StringUtils.isNotBlank(privateIpId)) {
                details.privateIpId(privateIpId.trim());
                changed = true;
            }
            if (!changed) {
                throw new IllegalArgumentException("请至少指定新的名称或绑定/解绑操作");
            }
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                PublicIp updated = vcnClient.updatePublicIp(UpdatePublicIpRequest.builder()
                        .publicIpId(publicIpId.trim())
                        .updatePublicIpDetails(details.build())
                        .build()).getPublicIp();
                return serializePublicIp(updated);
            }
        });
    }

    public void deleteReservedPublicIp(Long tenantId, String publicIpId) {
        if (StringUtils.isBlank(publicIpId)) {
            throw new IllegalArgumentException("publicIpId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "NETWORK_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            try (VirtualNetworkClient vcnClient = createClient(provider)) {
                vcnClient.deletePublicIp(DeletePublicIpRequest.builder()
                        .publicIpId(publicIpId.trim())
                        .build());
                return null;
            }
        });
    }

    private Map<String, Object> serializePublicIp(PublicIp ip) {
        Map<String, Object> item = new LinkedHashMap<>();
        if (ip == null) {
            return item;
        }
        item.put("id", safeStr(ip.getId()));
        item.put("displayName", safeStr(ip.getDisplayName()));
        item.put("ipAddress", safeStr(ip.getIpAddress()));
        item.put("lifetime", ip.getLifetime() != null ? ip.getLifetime().getValue() : "");
        item.put("scope", ip.getScope() != null ? ip.getScope().getValue() : "");
        item.put("lifecycleState", ip.getLifecycleState() != null ? ip.getLifecycleState().getValue() : "");
        item.put("assignedEntityType", ip.getAssignedEntityType() != null ? ip.getAssignedEntityType().getValue() : "");
        item.put("assignedEntityId", safeStr(ip.getAssignedEntityId()));
        item.put("compartmentId", safeStr(ip.getCompartmentId()));
        item.put("timeCreated", formatDate(ip.getTimeCreated()));
        return item;
    }

    private Tenant loadOciTenant(Long tenantId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("tenantId 不能为空");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("未找到对应租户记录"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("网络管理仅支持 OCI 租户");
        }
        return tenant;
    }

    private VirtualNetworkClient createClient(SimpleAuthenticationDetailsProvider provider) {
        return VirtualNetworkClient.builder()
                .clientConfigurator(ProxyContext.get())
                .build(provider);
    }

    private List<String> resolveCompartmentIds(Tenant tenant, String rootCompartmentId) {
        Set<String> ids = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(rootCompartmentId)) {
            ids.add(rootCompartmentId);
        }
        try {
            List<String> all = OciUtils.getAllCompartmentIds(tenant);
            if (all != null) {
                for (String cid : all) {
                    if (StringUtils.isNotBlank(cid)) {
                        ids.add(cid);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("getAllCompartmentIds fallback to root compartment for tenant {}: {}", tenant.getId(), e.getMessage());
        }
        return new ArrayList<>(ids);
    }

    private String resolveRegionCode(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        if (provider != null && provider.getRegion() != null && StringUtils.isNotBlank(provider.getRegion().getRegionId())) {
            return provider.getRegion().getRegionId();
        }
        if (StringUtils.isNotBlank(tenant.getRegion())) {
            String code = RegionEnum.getRegionCode(tenant.getRegion());
            return StringUtils.isNotBlank(code) ? code : tenant.getRegion();
        }
        return "";
    }

    private List<Vcn> safeListVcns(VirtualNetworkClient client, String compartmentId) {
        try {
            List<Vcn> items = client.listVcns(ListVcnsRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listVcns failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<Subnet> safeListSubnets(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<Subnet> items = client.listSubnets(ListSubnetsRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listSubnets failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<RouteTable> safeListRouteTables(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<RouteTable> items = client.listRouteTables(ListRouteTablesRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listRouteTables failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<SecurityList> safeListSecurityLists(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<SecurityList> items = client.listSecurityLists(ListSecurityListsRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listSecurityLists failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<InternetGateway> safeListInternetGateways(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<InternetGateway> items = client.listInternetGateways(ListInternetGatewaysRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listInternetGateways failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<NatGateway> safeListNatGateways(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<NatGateway> items = client.listNatGateways(ListNatGatewaysRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listNatGateways failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<ServiceGateway> safeListServiceGateways(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<ServiceGateway> items = client.listServiceGateways(ListServiceGatewaysRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listServiceGateways failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<NetworkSecurityGroup> safeListNsgs(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<NetworkSecurityGroup> items = client.listNetworkSecurityGroups(ListNetworkSecurityGroupsRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listNetworkSecurityGroups failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<DhcpOptions> safeListDhcpOptions(VirtualNetworkClient client, String compartmentId, String vcnId) {
        try {
            List<DhcpOptions> items = client.listDhcpOptions(ListDhcpOptionsRequest.builder()
                    .compartmentId(compartmentId).vcnId(vcnId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listDhcpOptions failed vcn={}: {}", vcnId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<PublicIp> safeListRegionalPublicIps(VirtualNetworkClient client, String compartmentId) {
        try {
            List<PublicIp> items = client.listPublicIps(ListPublicIpsRequest.builder()
                    .compartmentId(compartmentId)
                    .scope(ListPublicIpsRequest.Scope.Region)
                    .build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listPublicIps failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> serializeVcn(Vcn vcn) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", safeStr(vcn.getId()));
        m.put("displayName", safeStr(vcn.getDisplayName()));
        m.put("compartmentId", safeStr(vcn.getCompartmentId()));
        m.put("cidrBlock", safeStr(vcn.getCidrBlock()));
        m.put("cidrBlocks", vcn.getCidrBlocks() != null ? vcn.getCidrBlocks() : Collections.emptyList());
        m.put("ipv6CidrBlocks", vcn.getIpv6CidrBlocks() != null ? vcn.getIpv6CidrBlocks() : Collections.emptyList());
        m.put("dnsLabel", safeStr(vcn.getDnsLabel()));
        m.put("vcnDomainName", safeStr(vcn.getVcnDomainName()));
        m.put("defaultRouteTableId", safeStr(vcn.getDefaultRouteTableId()));
        m.put("defaultSecurityListId", safeStr(vcn.getDefaultSecurityListId()));
        m.put("defaultDhcpOptionsId", safeStr(vcn.getDefaultDhcpOptionsId()));
        m.put("lifecycleState", vcn.getLifecycleState() != null ? vcn.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(vcn.getTimeCreated()));
        return m;
    }

    private Map<String, Object> serializeIngressRule(int index, IngressSecurityRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", index);
        m.put("source", safeStr(r.getSource()));
        m.put("sourceType", r.getSourceType() != null ? r.getSourceType().getValue() : "CIDR_BLOCK");
        m.put("protocol", safeStr(r.getProtocol()));
        m.put("protocolLabel", protocolLabel(r.getProtocol()));
        m.put("isStateless", Boolean.TRUE.equals(r.getIsStateless()));
        m.put("portRange", formatPortRange(r.getTcpOptions(), r.getUdpOptions()));
        m.put("icmpInfo", formatIcmp(r.getIcmpOptions()));
        m.put("description", safeStr(r.getDescription()));
        return m;
    }

    private Map<String, Object> serializeEgressRule(int index, EgressSecurityRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", index);
        m.put("destination", safeStr(r.getDestination()));
        m.put("destinationType", r.getDestinationType() != null ? r.getDestinationType().getValue() : "CIDR_BLOCK");
        m.put("protocol", safeStr(r.getProtocol()));
        m.put("protocolLabel", protocolLabel(r.getProtocol()));
        m.put("isStateless", Boolean.TRUE.equals(r.getIsStateless()));
        m.put("portRange", formatPortRange(r.getTcpOptions(), r.getUdpOptions()));
        m.put("icmpInfo", formatIcmp(r.getIcmpOptions()));
        m.put("description", safeStr(r.getDescription()));
        return m;
    }

    private static String protocolLabel(String protocol) {
        if (protocol == null) return "";
        String p = protocol.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(p)) return "All";
        if ("6".equals(p)) return "TCP";
        if ("17".equals(p)) return "UDP";
        if ("1".equals(p)) return "ICMP";
        if ("58".equals(p)) return "ICMPv6";
        return protocol;
    }

    private static String normalizeProtocol(String protocol) {
        if (StringUtils.isBlank(protocol)) return "6";
        String p = protocol.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(p)) return "all";
        if ("tcp".equals(p) || "6".equals(p)) return "6";
        if ("udp".equals(p) || "17".equals(p)) return "17";
        if ("icmp".equals(p) || "1".equals(p)) return "1";
        if ("icmpv6".equals(p) || "58".equals(p)) return "58";
        return p;
    }

    private static PortRange buildPortRange(String protocol, Integer min, Integer max) {
        if (!"6".equals(protocol) && !"17".equals(protocol)) {
            return null;
        }
        if (min == null && max == null) {
            return null;
        }
        int start = min != null ? min : max;
        int end = max != null ? max : start;
        if (start < 1 || start > 65535 || end < 1 || end > 65535 || start > end) {
            throw new IllegalArgumentException("端口范围必须在 1–65535 之间且起始端口不大于结束端口");
        }
        return PortRange.builder().min(start).max(end).build();
    }

    private static String formatPortRange(TcpOptions tcp, UdpOptions udp) {
        PortRange dest = null;
        if (tcp != null && tcp.getDestinationPortRange() != null) {
            dest = tcp.getDestinationPortRange();
        } else if (udp != null && udp.getDestinationPortRange() != null) {
            dest = udp.getDestinationPortRange();
        }
        if (dest == null || dest.getMin() == null) {
            return "All";
        }
        if (dest.getMax() == null || dest.getMin().equals(dest.getMax())) {
            return String.valueOf(dest.getMin());
        }
        return dest.getMin() + "-" + dest.getMax();
    }

    private static String formatIcmp(IcmpOptions icmp) {
        if (icmp == null || icmp.getType() == null) {
            return "";
        }
        return icmp.getCode() != null
                ? "Type " + icmp.getType() + ", Code " + icmp.getCode()
                : "Type " + icmp.getType();
    }

    private static String inferEntityType(String ocid) {
        if (ocid == null) return "OTHER";
        if (ocid.contains(".internetgateway.")) return "IGW";
        if (ocid.contains(".natgateway.")) return "NAT";
        if (ocid.contains(".servicegateway.")) return "SGW";
        if (ocid.contains(".localpeeringgateway.")) return "LPG";
        if (ocid.contains(".drg.")) return "DRG";
        return "OTHER";
    }

    private static void validateCidr(String cidr, String label) {
        if (StringUtils.isBlank(cidr)) {
            throw new IllegalArgumentException(label + " 不能为空");
        }
        String trimmed = cidr.trim();
        if (!trimmed.contains("/") || trimmed.length() > 64) {
            throw new IllegalArgumentException(label + " 格式无效，例如 10.0.0.0/16 或 0.0.0.0/0");
        }
    }

    private static String deriveDefaultSubnetCidr(String vcnCidr) {
        if (vcnCidr == null || !vcnCidr.contains("/")) {
            return null;
        }
        String[] parts = vcnCidr.split("/");
        if (parts.length != 2) return null;
        String[] octets = parts[0].split("\\.");
        if (octets.length != 4) return null;
        try {
            int prefix = Integer.parseInt(parts[1]);
            if (prefix <= 24) {
                return octets[0] + "." + octets[1] + ".0.0/24";
            }
            return vcnCidr;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String formatDate(Date date) {
        if (date == null) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date) + " UTC";
    }
}
