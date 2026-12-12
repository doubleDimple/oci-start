package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.BlockstorageClient;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.VirtualNetwork;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.PublicIp;
import com.oracle.bmc.core.model.Volume;
import com.oracle.bmc.core.model.VolumeAttachment;
import com.oracle.bmc.core.requests.ListBootVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListBootVolumesRequest;
import com.oracle.bmc.core.requests.ListPublicIpsRequest;
import com.oracle.bmc.core.requests.ListVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListVolumesRequest;
import com.oracle.bmc.core.responses.ListBootVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListBootVolumesResponse;
import com.oracle.bmc.core.responses.ListPublicIpsResponse;
import com.oracle.bmc.core.responses.ListVolumeAttachmentsResponse;
import com.oracle.bmc.core.responses.ListVolumesResponse;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.AvailabilityDomain;
import com.oracle.bmc.identity.model.Compartment;
import com.oracle.bmc.identity.requests.ListAvailabilityDomainsRequest;
import com.oracle.bmc.identity.requests.ListCompartmentsRequest;
import com.oracle.bmc.identity.responses.ListAvailabilityDomainsResponse;
import com.oracle.bmc.identity.responses.ListCompartmentsResponse;
import com.oracle.bmc.resourcesearch.ResourceSearch;
import com.oracle.bmc.resourcesearch.ResourceSearchClient;
import com.oracle.bmc.resourcesearch.model.FreeTextSearchDetails;
import com.oracle.bmc.resourcesearch.model.ResourceSummary;
import com.oracle.bmc.resourcesearch.model.ResourceType;
import com.oracle.bmc.resourcesearch.model.SearchDetails;
import com.oracle.bmc.resourcesearch.model.StructuredSearchDetails;
import com.oracle.bmc.resourcesearch.requests.ListResourceTypesRequest;
import com.oracle.bmc.resourcesearch.requests.SearchResourcesRequest;
import com.oracle.bmc.resourcesearch.responses.ListResourceTypesResponse;
import com.oracle.bmc.resourcesearch.responses.SearchResourcesResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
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
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI 全局资源搜索与孤儿/闲置计费资源巡检服务（Resource Search + Core APIs）：
 * - 通过 OCI Resource Search 快速盘点区域内全区间活跃资源与类型分布
 * - 精准识别未挂载数据卷、未挂载引导卷、未绑定保留公网 IP 与已停机实例
 * - 支持 Structured Query 与 FreeText 全文检索全区任意资源
 */
@Slf4j
@Service
public class OciResourceSearchService {

    private static final String ACTIVE_RESOURCES_QUERY =
            "query all resources where lifeCycleState != 'TERMINATED' && lifeCycleState != 'DELETED'";
    private static final int MAX_AUDIT_SCAN_ITEMS = 500;
    private static final int MAX_QUERY_LIMIT = 200;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.-]{1,120}$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, ResourceSearch> searchClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Blockstorage> blockstorageClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory;

    @Autowired
    public OciResourceSearchService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> ResourceSearchClient.builder().clientConfigurator(ProxyContext.get()).build(provider),
                provider -> BlockstorageClient.builder().clientConfigurator(ProxyContext.get()).build(provider),
                provider -> ComputeClient.builder().clientConfigurator(ProxyContext.get()).build(provider),
                provider -> VirtualNetworkClient.builder().clientConfigurator(ProxyContext.get()).build(provider),
                provider -> IdentityClient.builder().clientConfigurator(ProxyContext.get()).build(provider)
        );
    }

    OciResourceSearchService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, ResourceSearch> searchClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Blockstorage> blockstorageClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory,
            Function<SimpleAuthenticationDetailsProvider, VirtualNetwork> vcnClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.searchClientFactory = searchClientFactory;
        this.blockstorageClientFactory = blockstorageClientFactory;
        this.computeClientFactory = computeClientFactory;
        this.vcnClientFactory = vcnClientFactory;
        this.identityClientFactory = identityClientFactory;
    }

    public Map<String, Object> auditResources(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        ResourceSearch searchClient = null;
        Blockstorage blockClient = null;
        Compute computeClient = null;
        VirtualNetwork vcnClient = null;
        Identity identityClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            searchClient = searchClientFactory.apply(provider);
            blockClient = blockstorageClientFactory.apply(provider);
            computeClient = computeClientFactory.apply(provider);
            vcnClient = vcnClientFactory.apply(provider);
            identityClient = identityClientFactory.apply(provider);

            List<String> warnings = new ArrayList<>();
            List<Map<String, Object>> idleFindings = new ArrayList<>();

            // 1. 全区活跃资源盘点（Resource Search）
            List<ResourceSummary> scanned = new ArrayList<>();
            boolean truncated = false;
            try {
                String page = null;
                int guard = 0;
                do {
                    int remaining = MAX_AUDIT_SCAN_ITEMS - scanned.size();
                    if (remaining <= 0) {
                        truncated = true;
                        break;
                    }
                    SearchResourcesResponse resp = searchClient.searchResources(SearchResourcesRequest.builder()
                            .limit(Math.min(100, remaining))
                            .page(page)
                            .searchDetails(StructuredSearchDetails.builder()
                                    .query(ACTIVE_RESOURCES_QUERY)
                                    .matchingContextType(SearchDetails.MatchingContextType.None)
                                    .build())
                            .build());
                    if (resp != null && resp.getResourceSummaryCollection() != null
                            && resp.getResourceSummaryCollection().getItems() != null) {
                        scanned.addAll(resp.getResourceSummaryCollection().getItems());
                    }
                    page = resp != null ? resp.getOpcNextPage() : null;
                } while (StringUtils.isNotBlank(page) && ++guard < 6);
                if (StringUtils.isNotBlank(page)) {
                    truncated = true;
                }
            } catch (Exception e) {
                log.warn("Resource Search 活跃资源盘点失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("全局资源检索失败: " + safeMessage(e));
            }

            Map<String, Integer> typeCounter = new HashMap<>();
            int stoppedInstanceCount = 0;
            for (ResourceSummary rs : scanned) {
                String type = StringUtils.defaultIfBlank(rs.getResourceType(), "Unknown");
                Integer prev = typeCounter.get(type);
                typeCounter.put(type, prev == null ? 1 : prev + 1);

                if ("Instance".equalsIgnoreCase(type) && "STOPPED".equalsIgnoreCase(rs.getLifecycleState())) {
                    stoppedInstanceCount++;
                    Map<String, Object> finding = new LinkedHashMap<>();
                    finding.put("category", "STOPPED_INSTANCE");
                    finding.put("severity", "LOW");
                    finding.put("resourceType", type);
                    finding.put("identifier", rs.getIdentifier());
                    finding.put("displayName", StringUtils.defaultIfBlank(rs.getDisplayName(), rs.getIdentifier()));
                    finding.put("compartmentId", rs.getCompartmentId());
                    finding.put("availabilityDomain", rs.getAvailabilityDomain());
                    finding.put("lifecycleState", rs.getLifecycleState());
                    finding.put("sizeInGBs", null);
                    finding.put("detail", "已停机实例（仍占用引导卷配额与可能产生的块存储费用）");
                    finding.put("timeCreated", formatDate(rs.getTimeCreated()));
                    idleFindings.add(finding);
                }
            }

            // 2. 收集活跃区间与可用域
            Set<String> compartmentIds = resolveCompartmentIds(identityClient, tenancyId, scanned, warnings);
            List<String> availabilityDomains = resolveAvailabilityDomains(identityClient, tenancyId, warnings);

            // 3. 检测未挂载的数据块存储卷（Unattached Block Volumes）
            int unattachedBlockCount = 0;
            long unattachedStorageGb = 0L;
            try {
                Set<String> attachedVolIds = new HashSet<>();
                for (String cid : compartmentIds) {
                    ListVolumeAttachmentsResponse attResp = computeClient.listVolumeAttachments(
                            ListVolumeAttachmentsRequest.builder().compartmentId(cid).build());
                    if (attResp != null && attResp.getItems() != null) {
                        for (VolumeAttachment att : attResp.getItems()) {
                            if (att.getLifecycleState() == VolumeAttachment.LifecycleState.Attached
                                    || att.getLifecycleState() == VolumeAttachment.LifecycleState.Attaching) {
                                attachedVolIds.add(att.getVolumeId());
                            }
                        }
                    }
                }
                for (String cid : compartmentIds) {
                    ListVolumesResponse volResp = blockClient.listVolumes(
                            ListVolumesRequest.builder().compartmentId(cid).build());
                    if (volResp != null && volResp.getItems() != null) {
                        for (Volume vol : volResp.getItems()) {
                            if (vol.getLifecycleState() != Volume.LifecycleState.Available) {
                                continue;
                            }
                            if (!attachedVolIds.contains(vol.getId())) {
                                unattachedBlockCount++;
                                long gb = vol.getSizeInGBs() != null ? vol.getSizeInGBs() : 0L;
                                unattachedStorageGb += gb;
                                Map<String, Object> finding = new LinkedHashMap<>();
                                finding.put("category", "UNATTACHED_BLOCK_VOLUME");
                                finding.put("severity", "HIGH");
                                finding.put("resourceType", "Volume");
                                finding.put("identifier", vol.getId());
                                finding.put("displayName", StringUtils.defaultIfBlank(vol.getDisplayName(), vol.getId()));
                                finding.put("compartmentId", vol.getCompartmentId());
                                finding.put("availabilityDomain", vol.getAvailabilityDomain());
                                finding.put("lifecycleState", vol.getLifecycleState().getValue());
                                finding.put("sizeInGBs", gb);
                                finding.put("vpusPerGB", vol.getVpusPerGB());
                                finding.put("detail", gb + " GB 未挂载数据卷（持续占用 200GB 免费额度或按量计费）");
                                finding.put("timeCreated", formatDate(vol.getTimeCreated()));
                                idleFindings.add(finding);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("检测未挂载块存储失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("未挂载块存储检测未完成: " + safeMessage(e));
            }

            // 4. 检测未挂载的引导卷（Unattached Boot Volumes）
            int unattachedBootCount = 0;
            try {
                Set<String> attachedBootIds = new HashSet<>();
                for (String cid : compartmentIds) {
                    for (String ad : availabilityDomains) {
                        ListBootVolumeAttachmentsResponse attResp = computeClient.listBootVolumeAttachments(
                                ListBootVolumeAttachmentsRequest.builder()
                                        .availabilityDomain(ad)
                                        .compartmentId(cid)
                                        .build());
                        if (attResp != null && attResp.getItems() != null) {
                            for (BootVolumeAttachment att : attResp.getItems()) {
                                if (att.getLifecycleState() == BootVolumeAttachment.LifecycleState.Attached
                                        || att.getLifecycleState() == BootVolumeAttachment.LifecycleState.Attaching) {
                                    attachedBootIds.add(att.getBootVolumeId());
                                }
                            }
                        }
                    }
                }
                for (String cid : compartmentIds) {
                    for (String ad : availabilityDomains) {
                        ListBootVolumesResponse bvResp = blockClient.listBootVolumes(
                                ListBootVolumesRequest.builder()
                                        .availabilityDomain(ad)
                                        .compartmentId(cid)
                                        .build());
                        if (bvResp != null && bvResp.getItems() != null) {
                            for (BootVolume bv : bvResp.getItems()) {
                                if (bv.getLifecycleState() != BootVolume.LifecycleState.Available) {
                                    continue;
                                }
                                if (!attachedBootIds.contains(bv.getId())) {
                                    unattachedBootCount++;
                                    long gb = bv.getSizeInGBs() != null ? bv.getSizeInGBs() : 0L;
                                    unattachedStorageGb += gb;
                                    Map<String, Object> finding = new LinkedHashMap<>();
                                    finding.put("category", "UNATTACHED_BOOT_VOLUME");
                                    finding.put("severity", "HIGH");
                                    finding.put("resourceType", "BootVolume");
                                    finding.put("identifier", bv.getId());
                                    finding.put("displayName", StringUtils.defaultIfBlank(bv.getDisplayName(), bv.getId()));
                                    finding.put("compartmentId", bv.getCompartmentId());
                                    finding.put("availabilityDomain", bv.getAvailabilityDomain());
                                    finding.put("lifecycleState", bv.getLifecycleState().getValue());
                                    finding.put("sizeInGBs", gb);
                                    finding.put("vpusPerGB", bv.getVpusPerGB());
                                    finding.put("detail", gb + " GB 孤儿引导卷（删机遗留，持续占用存储额度）");
                                    finding.put("timeCreated", formatDate(bv.getTimeCreated()));
                                    idleFindings.add(finding);
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("检测未挂载引导卷失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("未挂载引导卷检测未完成: " + safeMessage(e));
            }

            // 5. 检测未绑定的保留公网 IP（Unassigned Reserved Public IPs）
            int unassignedPublicIpCount = 0;
            try {
                for (String cid : compartmentIds) {
                    ListPublicIpsResponse ipResp = vcnClient.listPublicIps(ListPublicIpsRequest.builder()
                            .scope(ListPublicIpsRequest.Scope.Region)
                            .lifetime(ListPublicIpsRequest.Lifetime.Reserved)
                            .compartmentId(cid)
                            .build());
                    if (ipResp != null && ipResp.getItems() != null) {
                        for (PublicIp ip : ipResp.getItems()) {
                            if (ip.getLifecycleState() == PublicIp.LifecycleState.Available
                                    && StringUtils.isBlank(ip.getAssignedEntityId())) {
                                unassignedPublicIpCount++;
                                Map<String, Object> finding = new LinkedHashMap<>();
                                finding.put("category", "UNASSIGNED_RESERVED_IP");
                                finding.put("severity", "MEDIUM");
                                finding.put("resourceType", "PublicIp");
                                finding.put("identifier", ip.getId());
                                finding.put("displayName", StringUtils.defaultIfBlank(ip.getDisplayName(), ip.getIpAddress()));
                                finding.put("compartmentId", ip.getCompartmentId());
                                finding.put("availabilityDomain", null);
                                finding.put("lifecycleState", ip.getLifecycleState().getValue());
                                finding.put("ipAddress", ip.getIpAddress());
                                finding.put("sizeInGBs", null);
                                finding.put("detail", "未绑定保留公网 IP (" + ip.getIpAddress() + ")，占用保留 IP 配额");
                                finding.put("timeCreated", formatDate(ip.getTimeCreated()));
                                idleFindings.add(finding);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("检测未绑定保留公网 IP 失败 tenantId={}: {}", tenantId, e.getMessage());
                warnings.add("未绑定保留公网 IP 检测未完成: " + safeMessage(e));
            }

            // 类型分布按数量降序排序
            List<Map<String, Object>> typeCounts = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : typeCounter.entrySet()) {
                Map<String, Object> tc = new LinkedHashMap<>();
                tc.put("resourceType", entry.getKey());
                tc.put("count", entry.getValue());
                typeCounts.add(tc);
            }
            Collections.sort(typeCounts, new Comparator<Map<String, Object>>() {
                @Override
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    int cmp = Integer.compare((Integer) b.get("count"), (Integer) a.get("count"));
                    if (cmp != 0) return cmp;
                    return String.valueOf(a.get("resourceType")).compareToIgnoreCase(String.valueOf(b.get("resourceType")));
                }
            });

            // 闲置风险按严重级别排序 HIGH > MEDIUM > LOW
            Collections.sort(idleFindings, new Comparator<Map<String, Object>>() {
                @Override
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    return Integer.compare(severityRank(String.valueOf(a.get("severity"))),
                            severityRank(String.valueOf(b.get("severity"))));
                }
            });

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalResources", scanned.size());
            summary.put("resourceTypeCount", typeCounts.size());
            summary.put("idleTotalCount", idleFindings.size());
            summary.put("unattachedBlockVolumeCount", unattachedBlockCount);
            summary.put("unattachedBootVolumeCount", unattachedBootCount);
            summary.put("unattachedStorageGb", unattachedStorageGb);
            summary.put("unassignedPublicIpCount", unassignedPublicIpCount);
            summary.put("stoppedInstanceCount", stoppedInstanceCount);
            summary.put("compartmentCount", compartmentIds.size());
            summary.put("truncated", truncated);
            summary.put("hasPartialErrors", !warnings.isEmpty());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("summary", summary);
            result.put("typeCounts", typeCounts);
            result.put("idleFindings", idleFindings);
            result.put("warnings", warnings);
            return result;
        } finally {
            closeQuietly(identityClient);
            closeQuietly(vcnClient);
            closeQuietly(computeClient);
            closeQuietly(blockClient);
            closeQuietly(searchClient);
            TenantProxyBinder.clear();
        }
    }

    public Map<String, Object> searchResources(
            Long tenantId,
            String mode,
            String keyword,
            String resourceType,
            String lifecycleState,
            String customQuery,
            Integer limit,
            String page) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        int resolvedLimit = limit != null ? Math.max(1, Math.min(MAX_QUERY_LIMIT, limit)) : 50;
        String resolvedMode = StringUtils.trimToEmpty(mode).toUpperCase(Locale.ROOT);
        if (resolvedMode.isEmpty()) {
            resolvedMode = "STRUCTURED";
        }

        final SearchDetails details;
        final String executedQuery;
        if ("FREETEXT".equals(resolvedMode)) {
            String text = StringUtils.trimToNull(keyword);
            if (text == null) {
                throw new IllegalArgumentException("全文搜索关键词不能为空");
            }
            if (text.length() > 200) {
                throw new IllegalArgumentException("搜索关键词不能超过 200 个字符");
            }
            executedQuery = text;
            details = FreeTextSearchDetails.builder()
                    .text(text)
                    .matchingContextType(SearchDetails.MatchingContextType.None)
                    .build();
        } else if ("STRUCTURED".equals(resolvedMode)) {
            executedQuery = buildStructuredQuery(resourceType, lifecycleState, keyword, customQuery);
            details = StructuredSearchDetails.builder()
                    .query(executedQuery)
                    .matchingContextType(SearchDetails.MatchingContextType.None)
                    .build();
        } else {
            throw new IllegalArgumentException("不支持的搜索模式: " + mode);
        }

        TenantProxyBinder.applyForTenant(tenant);
        ResourceSearch searchClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            searchClient = searchClientFactory.apply(provider);

            SearchResourcesRequest.Builder reqBuilder = SearchResourcesRequest.builder()
                    .limit(resolvedLimit)
                    .searchDetails(details);
            if (StringUtils.isNotBlank(page)) {
                reqBuilder.page(page.trim());
            }

            SearchResourcesResponse resp = searchClient.searchResources(reqBuilder.build());
            List<Map<String, Object>> items = new ArrayList<>();
            if (resp != null && resp.getResourceSummaryCollection() != null
                    && resp.getResourceSummaryCollection().getItems() != null) {
                for (ResourceSummary rs : resp.getResourceSummaryCollection().getItems()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("identifier", rs.getIdentifier());
                    row.put("resourceType", rs.getResourceType());
                    row.put("displayName", StringUtils.defaultIfBlank(rs.getDisplayName(), rs.getIdentifier()));
                    row.put("compartmentId", rs.getCompartmentId());
                    row.put("availabilityDomain", rs.getAvailabilityDomain());
                    row.put("lifecycleState", rs.getLifecycleState());
                    row.put("timeCreated", formatDate(rs.getTimeCreated()));
                    row.put("freeformTags", rs.getFreeformTags() != null ? rs.getFreeformTags() : Collections.emptyMap());
                    items.add(row);
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("mode", resolvedMode);
            result.put("query", executedQuery);
            result.put("count", items.size());
            result.put("nextPage", resp != null ? resp.getOpcNextPage() : null);
            result.put("items", items);
            return result;
        } finally {
            closeQuietly(searchClient);
            TenantProxyBinder.clear();
        }
    }

    public List<String> listResourceTypes(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        requireTenancyId(tenant);

        TenantProxyBinder.applyForTenant(tenant);
        ResourceSearch searchClient = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            searchClient = searchClientFactory.apply(provider);

            List<String> names = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListResourceTypesResponse resp = searchClient.listResourceTypes(
                        ListResourceTypesRequest.builder().limit(100).page(page).build());
                if (resp != null && resp.getItems() != null) {
                    for (ResourceType rt : resp.getItems()) {
                        if (StringUtils.isNotBlank(rt.getName())) {
                            names.add(rt.getName());
                        }
                    }
                }
                page = resp != null ? resp.getOpcNextPage() : null;
            } while (StringUtils.isNotBlank(page) && ++guard < 10);
            Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
            return names;
        } finally {
            closeQuietly(searchClient);
            TenantProxyBinder.clear();
        }
    }

    static String buildStructuredQuery(String resourceType, String lifecycleState, String keyword, String customQuery) {
        String custom = StringUtils.trimToNull(customQuery);
        if (custom != null) {
            if (custom.length() > 1000) {
                throw new IllegalArgumentException("自定义查询语句长度不能超过 1000 字符");
            }
            if (!custom.toLowerCase(Locale.ROOT).startsWith("query ")) {
                throw new IllegalArgumentException("自定义结构化查询必须以 'query ' 开头");
            }
            return custom;
        }

        String type = StringUtils.trimToNull(resourceType);
        String target;
        if (type == null || "ALL".equalsIgnoreCase(type)) {
            target = "all resources";
        } else {
            if (!SAFE_IDENTIFIER.matcher(type).matches()) {
                throw new IllegalArgumentException("无效的资源类型: " + type);
            }
            target = type.toLowerCase(Locale.ROOT) + " resources";
        }

        List<String> clauses = new ArrayList<>();
        String state = StringUtils.trimToNull(lifecycleState);
        if (state == null || "ACTIVE_ONLY".equalsIgnoreCase(state)) {
            clauses.add("lifeCycleState != 'TERMINATED'");
            clauses.add("lifeCycleState != 'DELETED'");
        } else if (!"ALL".equalsIgnoreCase(state)) {
            if (!SAFE_IDENTIFIER.matcher(state).matches()) {
                throw new IllegalArgumentException("无效的生命周期状态: " + state);
            }
            clauses.add("lifeCycleState = '" + state.toUpperCase(Locale.ROOT) + "'");
        }

        String kw = StringUtils.trimToNull(keyword);
        if (kw != null) {
            if (kw.length() > 120) {
                throw new IllegalArgumentException("关键词不能超过 120 个字符");
            }
            String escaped = escapeSingleQuote(kw);
            clauses.add("(displayName =~ '" + escaped + "' || identifier = '" + escaped + "')");
        }

        if (clauses.isEmpty()) {
            return "query " + target;
        }
        return "query " + target + " where " + String.join(" && ", clauses);
    }

    private Set<String> resolveCompartmentIds(
            Identity identityClient,
            String tenancyId,
            List<ResourceSummary> scanned,
            List<String> warnings) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(tenancyId);
        if (scanned != null) {
            for (ResourceSummary rs : scanned) {
                if (StringUtils.isNotBlank(rs.getCompartmentId())) {
                    ids.add(rs.getCompartmentId().trim());
                }
            }
        }
        try {
            ListCompartmentsResponse resp = identityClient.listCompartments(ListCompartmentsRequest.builder()
                    .compartmentId(tenancyId)
                    .compartmentIdInSubtree(true)
                    .accessLevel(ListCompartmentsRequest.AccessLevel.Accessible)
                    .lifecycleState(Compartment.LifecycleState.Active)
                    .limit(200)
                    .build());
            if (resp != null && resp.getItems() != null) {
                for (Compartment c : resp.getItems()) {
                    if (StringUtils.isNotBlank(c.getId())) {
                        ids.add(c.getId());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("列出子区间失败，将使用根区间与已检索区间: {}", e.getMessage());
            warnings.add("部分子区间枚举受限，仅检查可访问区间");
        }
        return ids;
    }

    private List<String> resolveAvailabilityDomains(
            Identity identityClient,
            String tenancyId,
            List<String> warnings) {
        List<String> ads = new ArrayList<>();
        try {
            ListAvailabilityDomainsResponse resp = identityClient.listAvailabilityDomains(
                    ListAvailabilityDomainsRequest.builder().compartmentId(tenancyId).build());
            if (resp != null && resp.getItems() != null) {
                for (AvailabilityDomain ad : resp.getItems()) {
                    if (StringUtils.isNotBlank(ad.getName())) {
                        ads.add(ad.getName());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查询可用域失败: {}", e.getMessage());
            warnings.add("可用域列表读取失败，引导卷检测可能不完整");
        }
        return ads;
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

    private static String requireTenancyId(Tenant tenant) {
        String id = StringUtils.trimToNull(tenant.getTenancy());
        if (id == null) {
            throw new IllegalArgumentException("租户缺少 Tenancy OCID");
        }
        return id;
    }

    private static String escapeSingleQuote(String raw) {
        return raw.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static int severityRank(String severity) {
        if ("HIGH".equalsIgnoreCase(severity)) return 1;
        if ("MEDIUM".equalsIgnoreCase(severity)) return 2;
        return 3;
    }

    private static String safeMessage(Exception e) {
        return (e != null && StringUtils.isNotBlank(e.getMessage())) ? e.getMessage() : "未知错误";
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI 客户端异常: {}", e.getMessage());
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
