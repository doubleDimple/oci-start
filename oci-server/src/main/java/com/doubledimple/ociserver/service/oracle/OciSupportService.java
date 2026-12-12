package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.cims.Incident;
import com.oracle.bmc.cims.IncidentClient;
import com.oracle.bmc.cims.model.ActivityItem;
import com.oracle.bmc.cims.model.CreateAccountItemDetails;
import com.oracle.bmc.cims.model.CreateCategoryDetails;
import com.oracle.bmc.cims.model.CreateIncident;
import com.oracle.bmc.cims.model.CreateIssueTypeDetails;
import com.oracle.bmc.cims.model.CreateItemDetails;
import com.oracle.bmc.cims.model.CreateResourceDetails;
import com.oracle.bmc.cims.model.CreateSubCategoryDetails;
import com.oracle.bmc.cims.model.CreateTechSupportItemDetails;
import com.oracle.bmc.cims.model.CreateTicketDetails;
import com.oracle.bmc.cims.model.IncidentResourceType;
import com.oracle.bmc.cims.model.IncidentSummary;
import com.oracle.bmc.cims.model.IssueType;
import com.oracle.bmc.cims.model.Item;
import com.oracle.bmc.cims.model.LifecycleState;
import com.oracle.bmc.cims.model.ProblemType;
import com.oracle.bmc.cims.model.Resource;
import com.oracle.bmc.cims.model.ServiceCategory;
import com.oracle.bmc.cims.model.Services;
import com.oracle.bmc.cims.model.SubCategories;
import com.oracle.bmc.cims.model.SubComponents;
import com.oracle.bmc.cims.model.Ticket;
import com.oracle.bmc.cims.model.UpdateActivityItemDetails;
import com.oracle.bmc.cims.model.UpdateIncident;
import com.oracle.bmc.cims.model.UpdateResourceDetails;
import com.oracle.bmc.cims.model.UpdateTicketDetails;
import com.oracle.bmc.cims.requests.CreateIncidentRequest;
import com.oracle.bmc.cims.requests.GetIncidentRequest;
import com.oracle.bmc.cims.requests.ListIncidentResourceTypesRequest;
import com.oracle.bmc.cims.requests.ListIncidentsRequest;
import com.oracle.bmc.cims.requests.UpdateIncidentRequest;
import com.oracle.bmc.cims.responses.CreateIncidentResponse;
import com.oracle.bmc.cims.responses.GetIncidentResponse;
import com.oracle.bmc.cims.responses.ListIncidentResourceTypesResponse;
import com.oracle.bmc.cims.responses.ListIncidentsResponse;
import com.oracle.bmc.cims.responses.UpdateIncidentResponse;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.model.BmcException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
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
 * OCI Support Management (CIMS API) 官方技术支持与账号工单服务：
 * - 查询多租户下的 Oracle 官方 SR 工单列表（TECH / ACCOUNT / LIMIT）
 * - 查看工单正文及与 Oracle 工程师的往来评论时间线
 * - 动态拉取官方工单服务分类树，一键创建新工单、追加回复、关闭或重开工单
 */
@Slf4j
@Service
public class OciSupportService {

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Incident> incidentClientFactory;
    private final BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver;

    @Autowired
    public OciSupportService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> IncidentClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                null
        );
    }

    OciSupportService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Incident> incidentClientFactory,
            BiFunction<Tenant, SimpleAuthenticationDetailsProvider, String> homeRegionResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.incidentClientFactory = incidentClientFactory;
        this.homeRegionResolver = homeRegionResolver != null ? homeRegionResolver : this::defaultResolveHomeRegion;
    }

    public Map<String, Object> getOverview(Long tenantId, String problemTypeFilter, String lifecycleStateFilter) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String userOcid = StringUtils.trimToNull(tenant.getTenantId());
        String resolvedProblemType = normalizeProblemTypeFilter(problemTypeFilter);
        LifecycleState parsedLifecycle = parseOptionalLifecycleState(lifecycleStateFilter);

        return withIncidentClient(tenant, (client, homeRegion) -> {
            List<IncidentSummary> raw = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListIncidentsRequest.Builder req = ListIncidentsRequest.builder()
                        .compartmentId(tenancyId)
                        .homeregion(homeRegion)
                        .problemType(resolvedProblemType)
                        .limit(50)
                        .page(page);
                if (userOcid != null) {
                    req.ocid(userOcid);
                }
                if (parsedLifecycle != null) {
                    req.lifecycleState(parsedLifecycle);
                }
                ListIncidentsResponse resp = client.listIncidents(req.build());
                if (resp != null && resp.getItems() != null) {
                    raw.addAll(resp.getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
            } while (StringUtils.isNotBlank(page) && ++guard < 3);

            int activeCount = 0;
            int closedCount = 0;
            List<Map<String, Object>> incidents = new ArrayList<>(raw.size());
            for (IncidentSummary item : raw) {
                Ticket ticket = item.getTicket();
                LifecycleState state = ticket != null ? ticket.getLifecycleState() : null;
                if (state == LifecycleState.Closed) closedCount++;
                else activeCount++;

                Map<String, Object> row = new LinkedHashMap<>();
                String resolvedTicketNumber = resolveTicketNumber(ticket, item.getMigratedSrNumber(), item.getKey());
                row.put("key", item.getKey());
                row.put("ticketNumber", resolvedTicketNumber);
                if (StringUtils.isNotBlank(item.getMigratedSrNumber())) {
                    row.put("migratedSrNumber", item.getMigratedSrNumber());
                }
                row.put("title", ticket != null ? ticket.getTitle() : "");
                row.put("severity", ticket != null && ticket.getSeverity() != null ? ticket.getSeverity().getValue() : "MEDIUM");
                row.put("problemType", item.getProblemType() != null ? item.getProblemType().getValue() : resolvedProblemType);
                row.put("lifecycleState", state != null ? state.getValue() : "ACTIVE");
                row.put("lifecycleDetails", ticket != null && ticket.getLifecycleDetails() != null
                        ? ticket.getLifecycleDetails().getValue() : null);
                row.put("timeCreated", ticket != null ? formatEpochSeconds(ticket.getTimeCreated()) : null);
                row.put("timeUpdated", ticket != null ? formatEpochSeconds(ticket.getTimeUpdated()) : null);
                row.put("isWritePermitted", item.getIsWritePermitted());
                incidents.add(row);
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalIncidents", incidents.size());
            summary.put("activeCount", activeCount);
            summary.put("closedCount", closedCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenancyId", tenancyId);
            result.put("region", tenant.getRegion());
            result.put("homeRegion", homeRegion);
            result.put("problemType", resolvedProblemType);
            result.put("summary", summary);
            result.put("incidents", incidents);
            result.put("warnings", warnings);
            return result;
        });
    }

    public Map<String, Object> getIncidentDetail(Long tenantId, String incidentKey, String problemType) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String safeKey = requireText(incidentKey, "incidentKey 不能为空");
        String userOcid = StringUtils.trimToNull(tenant.getTenantId());
        String resolvedProblemType = normalizeProblemTypeFilter(problemType);

        return withIncidentClient(tenant, (client, homeRegion) -> {
            GetIncidentRequest.Builder req = GetIncidentRequest.builder()
                    .incidentKey(safeKey)
                    .compartmentId(tenancyId)
                    .homeregion(homeRegion)
                    .problemtype(resolvedProblemType);
            if (userOcid != null) {
                req.ocid(userOcid);
            }
            GetIncidentResponse resp = client.getIncident(req.build());
            com.oracle.bmc.cims.model.Incident inc = resp.getIncident();
            Ticket ticket = inc != null ? inc.getTicket() : null;

            List<Map<String, Object>> activities = new ArrayList<>();
            if (ticket != null && ticket.getResourceList() != null) {
                for (Resource res : ticket.getResourceList()) {
                    Item it = res != null ? res.getItem() : null;
                    if (it instanceof ActivityItem) {
                        ActivityItem act = (ActivityItem) it;
                        Map<String, Object> aRow = new LinkedHashMap<>();
                        aRow.put("id", act.getId());
                        aRow.put("comments", act.getComments());
                        aRow.put("activityType", act.getActivityType() != null ? act.getActivityType().getValue() : null);
                        aRow.put("activityAuthor", act.getActivityAuthor() != null ? act.getActivityAuthor().getValue() : null);
                        aRow.put("timeCreated", formatEpochSeconds(act.getTimeCreated()));
                        activities.add(aRow);
                    }
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            String resolvedTicketNumber = resolveTicketNumber(
                    ticket,
                    inc != null ? inc.getMigratedSrNumber() : null,
                    inc != null ? StringUtils.defaultIfBlank(inc.getKey(), safeKey) : safeKey);
            out.put("key", inc != null ? StringUtils.defaultIfBlank(inc.getKey(), safeKey) : safeKey);
            out.put("ticketNumber", resolvedTicketNumber);
            if (inc != null && StringUtils.isNotBlank(inc.getMigratedSrNumber())) {
                out.put("migratedSrNumber", inc.getMigratedSrNumber());
            }
            out.put("title", ticket != null ? ticket.getTitle() : "");
            out.put("description", ticket != null ? ticket.getDescription() : "");
            out.put("severity", ticket != null && ticket.getSeverity() != null ? ticket.getSeverity().getValue() : "MEDIUM");
            out.put("problemType", inc != null && inc.getProblemType() != null ? inc.getProblemType().getValue() : resolvedProblemType);
            out.put("lifecycleState", ticket != null && ticket.getLifecycleState() != null ? ticket.getLifecycleState().getValue() : "ACTIVE");
            out.put("lifecycleDetails", ticket != null && ticket.getLifecycleDetails() != null ? ticket.getLifecycleDetails().getValue() : null);
            out.put("timeCreated", ticket != null ? formatEpochSeconds(ticket.getTimeCreated()) : null);
            out.put("timeUpdated", ticket != null ? formatEpochSeconds(ticket.getTimeUpdated()) : null);
            out.put("isWritePermitted", inc != null ? inc.getIsWritePermitted() : null);
            out.put("activities", activities);
            return out;
        });
    }

    public List<Map<String, Object>> listCategories(Long tenantId, String problemType) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String userOcid = StringUtils.trimToNull(tenant.getTenantId());
        List<String> candidates = resolveResourceTypeProblemTypes(problemType);

        return withIncidentClient(tenant, (client, homeRegion) -> {
            BmcException lastFormatError = null;
            for (int i = 0; i < candidates.size(); i++) {
                String candidate = candidates.get(i);
                try {
                    List<IncidentResourceType> rawItems = fetchIncidentResourceTypes(
                            client, tenancyId, homeRegion, userOcid, candidate);
                    return parseIncidentResourceTypes(rawItems);
                } catch (BmcException e) {
                    if (isProblemTypeFormatError(e) && i + 1 < candidates.size()) {
                        log.info("OCI ListIncidentResourceTypes problemType={} 返回格式错误，自动回退尝试 {}: {}",
                                candidate, candidates.get(i + 1), e.getMessage());
                        lastFormatError = e;
                        continue;
                    }
                    throw e;
                }
            }
            if (lastFormatError != null) {
                throw lastFormatError;
            }
            return Collections.emptyList();
        });
    }

    private List<IncidentResourceType> fetchIncidentResourceTypes(
            Incident client,
            String tenancyId,
            String homeRegion,
            String userOcid,
            String resourceProblemType) {
        List<IncidentResourceType> all = new ArrayList<>();
        String page = null;
        int guard = 0;
        do {
            ListIncidentResourceTypesRequest.Builder req = ListIncidentResourceTypesRequest.builder()
                    .compartmentId(tenancyId)
                    .problemType(resourceProblemType)
                    .homeregion(homeRegion)
                    .limit(100)
                    .page(page);
            if (userOcid != null) {
                req.ocid(userOcid);
            }
            ListIncidentResourceTypesResponse resp = client.listIncidentResourceTypes(req.build());
            if (resp != null && resp.getItems() != null) {
                all.addAll(resp.getItems());
            }
            page = resp != null ? resp.getOpcNextPage() : null;
        } while (StringUtils.isNotBlank(page) && ++guard < 5);
        return all;
    }

    /**
     * 兼容解析 OCI CIMS ListIncidentResourceTypes 的两种返回形态：
     * 1. MOS Taxonomy（problemType=TAXONOMY）：service(服务组) -> services(服务) -> serviceCategories -> subCategories
     * 2. Legacy 形态（LIMIT / LEGACY_LIMIT / 旧版）：resourceTypeKey -> serviceCategoryList -> issueTypeList
     */
    private static List<Map<String, Object>> parseIncidentResourceTypes(List<IncidentResourceType> items) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (items == null || items.isEmpty()) {
            return result;
        }
        Set<String> seenCatKeys = new LinkedHashSet<>();

        for (IncidentResourceType rt : items) {
            if (rt == null) continue;

            // 形态 1：MOS Taxonomy (problemType=TAXONOMY)
            List<Services> taxonomyServices = rt.getServices();
            if (taxonomyServices != null && !taxonomyServices.isEmpty()) {
                String groupLabel = extractPrimaryLabel(rt.getService());
                for (Services svc : taxonomyServices) {
                    if (svc == null) continue;
                    List<String[]> svcPairs = extractTaxonomyPairs(svc.getService());
                    if (svcPairs.isEmpty()) continue;

                    List<Map<String, Object>> subCats = parseTaxonomyServiceCategories(svc.getServiceCategories());
                    for (String[] pair : svcPairs) {
                        String key = pair[0];
                        String label = pair[1];
                        if (StringUtils.isBlank(key) || !seenCatKeys.add(key)) continue;
                        String displayName = StringUtils.isNotBlank(groupLabel)
                                && !groupLabel.equalsIgnoreCase(label)
                                ? groupLabel + " / " + label
                                : label;
                        Map<String, Object> catMap = new LinkedHashMap<>();
                        catMap.put("key", key);
                        catMap.put("name", displayName);
                        catMap.put("description", StringUtils.defaultIfBlank(svc.getSchema(), groupLabel));
                        catMap.put("subCategories", subCats);
                        result.add(catMap);
                    }
                }
                continue;
            }

            // 形态 2：Legacy (serviceCategoryList / resourceTypeKey)
            if (StringUtils.isNotBlank(rt.getResourceTypeKey())
                    || (rt.getServiceCategoryList() != null && !rt.getServiceCategoryList().isEmpty())) {
                String key = StringUtils.defaultIfBlank(rt.getResourceTypeKey(), rt.getName());
                if (StringUtils.isBlank(key) || !seenCatKeys.add(key)) continue;
                Map<String, Object> catMap = new LinkedHashMap<>();
                catMap.put("key", key);
                catMap.put("name", StringUtils.defaultIfBlank(rt.getLabel(), StringUtils.defaultIfBlank(rt.getName(), key)));
                catMap.put("description", rt.getDescription());
                List<Map<String, Object>> subCats = new ArrayList<>();
                if (rt.getServiceCategoryList() != null) {
                    for (ServiceCategory sc : rt.getServiceCategoryList()) {
                        if (sc == null) continue;
                        String scKey = StringUtils.defaultIfBlank(sc.getKey(), sc.getName());
                        if (StringUtils.isBlank(scKey)) continue;
                        Map<String, Object> scMap = new LinkedHashMap<>();
                        scMap.put("key", scKey);
                        scMap.put("name", StringUtils.defaultIfBlank(sc.getLabel(), StringUtils.defaultIfBlank(sc.getName(), scKey)));
                        List<Map<String, Object>> issues = new ArrayList<>();
                        if (sc.getIssueTypeList() != null) {
                            for (IssueType it : sc.getIssueTypeList()) {
                                if (it == null || StringUtils.isBlank(it.getIssueTypeKey())) continue;
                                Map<String, Object> itMap = new LinkedHashMap<>();
                                itMap.put("key", it.getIssueTypeKey());
                                itMap.put("name", StringUtils.defaultIfBlank(it.getLabel(),
                                        StringUtils.defaultIfBlank(it.getName(), it.getIssueTypeKey())));
                                issues.add(itMap);
                            }
                        }
                        scMap.put("issueTypes", issues);
                        subCats.add(scMap);
                    }
                }
                catMap.put("subCategories", subCats);
                result.add(catMap);
                continue;
            }

            // 形态 3：仅包含 service map 的扁平分类
            List<String[]> topPairs = extractTaxonomyPairs(rt.getService());
            for (String[] pair : topPairs) {
                if (StringUtils.isBlank(pair[0]) || !seenCatKeys.add(pair[0])) continue;
                Map<String, Object> catMap = new LinkedHashMap<>();
                catMap.put("key", pair[0]);
                catMap.put("name", pair[1]);
                catMap.put("description", rt.getDescription());
                catMap.put("subCategories", Collections.emptyList());
                result.add(catMap);
            }
        }
        return result;
    }

    private static List<Map<String, Object>> parseTaxonomyServiceCategories(List<SubCategories> categories) {
        List<Map<String, Object>> subCats = new ArrayList<>();
        if (categories == null || categories.isEmpty()) {
            return subCats;
        }
        Set<String> seenSubKeys = new LinkedHashSet<>();
        for (SubCategories sc : categories) {
            if (sc == null) continue;
            List<String[]> scPairs = extractTaxonomyPairs(sc.getServiceCategory());
            if (scPairs.isEmpty()) continue;

            List<Map<String, Object>> issues = new ArrayList<>();
            Set<String> seenIssueKeys = new LinkedHashSet<>();
            if (sc.getSubCategories() != null) {
                for (SubComponents comp : sc.getSubCategories()) {
                    if (comp == null) continue;
                    for (String[] subPair : extractTaxonomyPairs(comp.getSubCategory())) {
                        if (StringUtils.isBlank(subPair[0]) || !seenIssueKeys.add(subPair[0])) continue;
                        Map<String, Object> itMap = new LinkedHashMap<>();
                        itMap.put("key", subPair[0]);
                        itMap.put("name", subPair[1]);
                        issues.add(itMap);
                    }
                }
            }

            for (String[] scPair : scPairs) {
                if (StringUtils.isBlank(scPair[0]) || !seenSubKeys.add(scPair[0])) continue;
                Map<String, Object> scMap = new LinkedHashMap<>();
                scMap.put("key", scPair[0]);
                scMap.put("name", scPair[1]);
                scMap.put("issueTypes", issues);
                subCats.add(scMap);
            }
        }
        return subCats;
    }

    private static String extractPrimaryLabel(Map<String, String> map) {
        List<String[]> pairs = extractTaxonomyPairs(map);
        return pairs.isEmpty() ? null : pairs.get(0)[1];
    }

    /**
     * 从 CIMS MOS Taxonomy 的 Map&lt;String, String&gt; 提取 (key, label) 列表，同时兼容：
     * - 结构化字段 map：{"key"/"id"/"categoryKey": "...", "name"/"label": "..."}
     * - 键值映射 map：{"OCI_COMPUTE": "Compute"}（单条或多条）
     */
    private static List<String[]> extractTaxonomyPairs(Map<String, String> map) {
        if (map == null || map.isEmpty()) {
            return Collections.emptyList();
        }
        String structuredKey = firstNonBlank(map,
                "key", "id", "categoryKey", "subCategoryKey", "serviceKey", "serviceGroupKey",
                "resourceTypeKey", "issueTypeKey", "code");
        String structuredLabel = firstNonBlank(map,
                "label", "name", "displayName", "serviceName", "serviceGroupName",
                "categoryName", "subCategoryName", "title", "value");
        if (structuredKey != null && structuredLabel != null) {
            return Collections.singletonList(new String[]{structuredKey, structuredLabel});
        }
        List<String[]> out = new ArrayList<>(map.size());
        for (Map.Entry<String, String> entry : map.entrySet()) {
            String k = StringUtils.trimToNull(entry.getKey());
            if (k == null) continue;
            String v = StringUtils.trimToNull(entry.getValue());
            out.add(new String[]{k, v != null ? v : k});
        }
        return out;
    }

    private static String firstNonBlank(Map<String, String> map, String... keys) {
        for (String key : keys) {
            String val = StringUtils.trimToNull(map.get(key));
            if (val != null) return val;
        }
        return null;
    }

    /**
     * Oracle CIMS ListIncidentResourceTypes 接口对 problemType 的要求与 ListIncidents/CreateIncident 不同：
     * - TECH 技术支持工单必须传 TAXONOMY（传 TECH 会返回 400 INVALID_FORMAT: Unknown or wrong problem type）
     * - ACCOUNT 优先尝试 ACCOUNT，若服务端返回 400 INVALID_FORMAT 则自动回退 TAXONOMY
     * - LIMIT 优先尝试 LIMIT，其次 LEGACY_LIMIT，最后回退 TAXONOMY
     */
    static List<String> resolveResourceTypeProblemTypes(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "TECH".equals(val) || "TAXONOMY".equals(val)) {
            return Collections.singletonList("TAXONOMY");
        }
        if ("ACCOUNT".equals(val)) {
            return Arrays.asList("ACCOUNT", "TAXONOMY");
        }
        if ("LIMIT".equals(val)) {
            return Arrays.asList("LIMIT", "LEGACY_LIMIT", "TAXONOMY");
        }
        if ("LEGACY_LIMIT".equals(val)) {
            return Arrays.asList("LEGACY_LIMIT", "LIMIT", "TAXONOMY");
        }
        throw new IllegalArgumentException("不支持的工单类型: " + raw);
    }

    private static boolean isProblemTypeFormatError(BmcException e) {
        if (e == null || e.getStatusCode() != 400) {
            return false;
        }
        String code = StringUtils.trimToEmpty(e.getServiceCode());
        String msg = StringUtils.trimToEmpty(e.getMessage()).toLowerCase(Locale.ROOT);
        return "INVALID_FORMAT".equalsIgnoreCase(code)
                || msg.contains("problem type")
                || msg.contains("problemtype");
    }

    public Map<String, Object> createIncident(
            Long tenantId,
            String problemType,
            String severity,
            String title,
            String description,
            String categoryKey,
            String subCategoryKey,
            String issueTypeKey) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String userOcid = StringUtils.trimToNull(tenant.getTenantId());

        ProblemType parsedType = parseMutableProblemType(problemType);
        CreateTicketDetails.Severity parsedSeverity = parseSeverity(severity);
        String safeTitle = requireText(title, "工单标题不能为空");
        String safeDesc = requireText(description, "工单详细描述不能为空");
        String safeCatKey = requireText(categoryKey, "请选择工单主分类 (categoryKey)");
        String safeSubCatKey = StringUtils.trimToNull(subCategoryKey);
        String safeIssueKey = StringUtils.trimToNull(issueTypeKey);

        CreateCategoryDetails cat = CreateCategoryDetails.builder().categoryKey(safeCatKey).build();
        CreateSubCategoryDetails subCat = safeSubCatKey != null
                ? CreateSubCategoryDetails.builder().subCategoryKey(safeSubCatKey).build()
                : null;
        CreateIssueTypeDetails issueType = safeIssueKey != null
                ? CreateIssueTypeDetails.builder().issueTypeKey(safeIssueKey).build()
                : null;

        CreateItemDetails itemDetails;
        if (parsedType == ProblemType.Account) {
            CreateAccountItemDetails.Builder itemBuilder = CreateAccountItemDetails.builder()
                    .category(cat)
                    .name(safeTitle);
            if (subCat != null) itemBuilder.subCategory(subCat);
            if (issueType != null) itemBuilder.issueType(issueType);
            itemDetails = itemBuilder.build();
        } else {
            CreateTechSupportItemDetails.Builder itemBuilder = CreateTechSupportItemDetails.builder()
                    .category(cat)
                    .name(safeTitle);
            if (subCat != null) itemBuilder.subCategory(subCat);
            if (issueType != null) itemBuilder.issueType(issueType);
            itemDetails = itemBuilder.build();
        }

        return withIncidentClient(tenant, (client, homeRegion) -> {
            CreateResourceDetails resource = CreateResourceDetails.builder()
                    .item(itemDetails)
                    .region(StringUtils.defaultIfBlank(tenant.getRegionEn(), homeRegion))
                    .build();
            CreateTicketDetails ticket = CreateTicketDetails.builder()
                    .title(safeTitle)
                    .description(safeDesc)
                    .severity(parsedSeverity)
                    .resourceList(Collections.singletonList(resource))
                    .build();
            CreateIncident details = CreateIncident.builder()
                    .compartmentId(tenancyId)
                    .problemType(parsedType)
                    .ticket(ticket)
                    .build();

            CreateIncidentRequest.Builder req = CreateIncidentRequest.builder()
                    .createIncidentDetails(details)
                    .homeregion(homeRegion);
            if (userOcid != null) {
                req.ocid(userOcid);
            }
            CreateIncidentResponse resp = client.createIncident(req.build());
            com.oracle.bmc.cims.model.Incident created = resp.getIncident();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("key", created.getKey());
            out.put("ticketNumber", resolveTicketNumber(created.getTicket(), created.getMigratedSrNumber(), created.getKey()));
            out.put("title", created.getTicket() != null ? created.getTicket().getTitle() : safeTitle);
            return out;
        });
    }

    public Map<String, Object> updateIncident(
            Long tenantId,
            String incidentKey,
            String problemType,
            String actionType,
            String comments) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String userOcid = StringUtils.trimToNull(tenant.getTenantId());
        String safeKey = requireText(incidentKey, "incidentKey 不能为空");
        ProblemType parsedType = parseMutableProblemType(problemType);
        UpdateActivityItemDetails.ActivityType parsedAction = parseActivityType(actionType);
        String safeComments = requireText(comments, "回复/操作说明不能为空");

        return withIncidentClient(tenant, (client, homeRegion) -> {
            UpdateActivityItemDetails activity = UpdateActivityItemDetails.builder()
                    .activityType(parsedAction)
                    .comments(safeComments)
                    .build();
            UpdateResourceDetails res = UpdateResourceDetails.builder()
                    .item(activity)
                    .build();
            UpdateTicketDetails ticket = UpdateTicketDetails.builder()
                    .resource(res)
                    .build();
            UpdateIncident updateDetails = UpdateIncident.builder()
                    .problemType(parsedType)
                    .ticket(ticket)
                    .build();

            UpdateIncidentRequest.Builder req = UpdateIncidentRequest.builder()
                    .incidentKey(safeKey)
                    .compartmentId(tenancyId)
                    .homeregion(homeRegion)
                    .updateIncidentDetails(updateDetails);
            if (userOcid != null) {
                req.ocid(userOcid);
            }
            UpdateIncidentResponse resp = client.updateIncident(req.build());
            com.oracle.bmc.cims.model.Incident updated = resp != null ? resp.getIncident() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("key", updated != null ? updated.getKey() : safeKey);
            out.put("lifecycleState", updated != null && updated.getTicket() != null && updated.getTicket().getLifecycleState() != null
                    ? updated.getTicket().getLifecycleState().getValue() : null);
            return out;
        });
    }

    private <R> R withIncidentClient(Tenant tenant, BiFunction<Incident, String, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Incident client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String homeRegion = homeRegionResolver.apply(tenant, provider);
            client = incidentClientFactory.apply(provider);
            if (StringUtils.isNotBlank(homeRegion)) {
                client.setRegion(homeRegion);
            }
            return action.apply(client, homeRegion);
        } finally {
            closeQuietly(client);
            TenantProxyBinder.clear();
        }
    }

    private String defaultResolveHomeRegion(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        try {
            List<RegionSubscription> regions = OciUtils.queryRegions(provider);
            if (regions != null) {
                for (RegionSubscription rs : regions) {
                    if (Boolean.TRUE.equals(rs.getIsHomeRegion()) && StringUtils.isNotBlank(rs.getRegionName())) {
                        return rs.getRegionName();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查询 Support 主区域回退本地字段 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        if (StringUtils.isNotBlank(tenant.getRegionEn())) return tenant.getRegionEn().trim();
        String code = RegionEnum.getCodeByName(tenant.getRegion());
        if (StringUtils.isNotBlank(code)) return code;
        if (StringUtils.isNotBlank(tenant.getRegion())) return tenant.getRegion().trim();
        return "us-ashburn-1";
    }

    private static String normalizeProblemTypeFilter(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "TECH".equals(val)) return "TECH";
        if ("ACCOUNT".equals(val) || "LIMIT".equals(val)) return val;
        throw new IllegalArgumentException("不支持的工单类型: " + raw);
    }

    private static ProblemType parseMutableProblemType(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "TECH".equals(val)) return ProblemType.Tech;
        if ("ACCOUNT".equals(val)) return ProblemType.Account;
        if ("LIMIT".equals(val)) return ProblemType.Limit;
        throw new IllegalArgumentException("不支持的工单类型: " + raw);
    }

    private static LifecycleState parseOptionalLifecycleState(String raw) {
        String val = StringUtils.trimToNull(raw);
        if (val == null || "ALL".equalsIgnoreCase(val)) return null;
        if ("ACTIVE".equalsIgnoreCase(val)) return LifecycleState.Active;
        if ("CLOSED".equalsIgnoreCase(val)) return LifecycleState.Closed;
        throw new IllegalArgumentException("不支持的工单状态筛选: " + raw);
    }

    private static CreateTicketDetails.Severity parseSeverity(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "MEDIUM".equals(val)) return CreateTicketDetails.Severity.Medium;
        if ("LOW".equals(val)) return CreateTicketDetails.Severity.Low;
        if ("HIGH".equals(val)) return CreateTicketDetails.Severity.High;
        if ("HIGHEST".equals(val)) return CreateTicketDetails.Severity.Highest;
        throw new IllegalArgumentException("不支持的严重级别: " + raw);
    }

    private static UpdateActivityItemDetails.ActivityType parseActivityType(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "NOTES".equals(val) || "COMMENT".equals(val)) return UpdateActivityItemDetails.ActivityType.Notes;
        if ("CLOSE".equals(val)) return UpdateActivityItemDetails.ActivityType.Close;
        if ("REOPEN".equals(val)) return UpdateActivityItemDetails.ActivityType.Reopen;
        throw new IllegalArgumentException("不支持的工单操作类型: " + raw);
    }

    private Tenant requireTenant(Long tenantId, String permission) {
        if (tenantId == null) throw new IllegalArgumentException("tenantId 不能为空");
        Tenant tenant = tenantRepository.findById(tenantId).orElse(null);
        if (tenant == null) throw new IllegalArgumentException("租户不存在: " + tenantId);
        if (StringUtils.isNotBlank(permission)) OciPermissions.require(tenant, permission);
        return tenant;
    }

    private static String requireTenancyId(Tenant tenant) {
        String id = StringUtils.trimToNull(tenant.getTenancy());
        if (id == null) throw new IllegalArgumentException("租户缺少 Tenancy OCID");
        return id;
    }

    private static String requireText(String value, String message) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) throw new IllegalArgumentException(message);
        return trimmed;
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception e) {
            log.debug("关闭 OCI Support 客户端异常: {}", e.getMessage());
        }
    }

    private static String resolveTicketNumber(Ticket ticket, String migratedSrNumber, String key) {
        String fromTicket = ticket != null ? StringUtils.trimToNull(ticket.getTicketNumber()) : null;
        if (fromTicket != null) {
            return fromTicket;
        }
        String migrated = StringUtils.trimToNull(migratedSrNumber);
        if (migrated != null) {
            return migrated;
        }
        return StringUtils.trimToNull(key);
    }

    private static String formatEpochSeconds(Integer epochSeconds) {
        if (epochSeconds == null || epochSeconds <= 0) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(epochSeconds.longValue() * 1000L));
    }
}
