package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oracle.bmc.Region;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.http.ClientConfigurator;
import com.oracle.bmc.http.Priorities;
import com.oracle.bmc.http.client.HttpClient;
import com.oracle.bmc.http.client.HttpClientBuilder;
import com.oracle.bmc.http.client.HttpProvider;
import com.oracle.bmc.http.client.HttpRequest;
import com.oracle.bmc.http.client.HttpResponse;
import com.oracle.bmc.http.client.Method;
import com.oracle.bmc.http.client.StandardClientProperties;
import com.oracle.bmc.http.internal.AuthnClientFilter;
import com.oracle.bmc.http.signing.DefaultRequestSigner;
import com.oracle.bmc.http.signing.RequestSigner;
import com.oracle.bmc.http.signing.SigningStrategy;
import com.oracle.bmc.identity.model.RegionSubscription;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OCI 官方公告管理服务（Announcements Service REST API 20180904）。
 * 直接基于已有 oci-java-sdk-common 签名器与 HttpProvider 调用，零新增依赖且自动复用租户代理。
 */
@Slf4j
@Service
public class OciAnnouncementService {

    private static final String API_VERSION = "20180904";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Resource
    private TenantRepository tenantRepository;

    /**
     * 查询租户公告列表、已读状态及公告通知订阅清单。
     */
    public Map<String, Object> listAnnouncements(
            Long tenantId,
            String announcementType,
            String lifecycleState,
            Boolean isBanner,
            String search) {
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String compartmentId = provider.getTenantId();
            String region = resolveTargetRegion(tenant, provider);
            String baseEndpoint = buildAnnouncementsEndpoint(region);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("tenancyName", safeText(tenant.getTenancyName()));
            result.put("region", region);

            List<Map<String, Object>> announcements = new ArrayList<>();
            String announcementsWarning = null;
            int activeCount = 0;
            int actionRequiredCount = 0;
            int emergencyCount = 0;
            int unreadCount = 0;
            int bannerCount = 0;

            try (HttpClient client = createSignedClient(provider, baseEndpoint)) {
                // 1. 拉取公告列表（含 userStatuses）
                try {
                    HttpRequest req = client.createRequest(Method.GET)
                            .appendPathPart(API_VERSION)
                            .appendPathPart("announcements")
                            .query("compartmentId", compartmentId)
                            .query("limit", "100")
                            .query("sortBy", "timeOneValue")
                            .query("sortOrder", "DESC")
                            .header("Accept", "application/json");

                    if (StringUtils.isNotBlank(announcementType) && !"ALL".equalsIgnoreCase(announcementType)) {
                        req.query("announcementType", announcementType.trim().toUpperCase(Locale.ROOT));
                    }
                    if (StringUtils.isNotBlank(lifecycleState) && !"ALL".equalsIgnoreCase(lifecycleState)) {
                        req.query("lifecycleState", lifecycleState.trim().toUpperCase(Locale.ROOT));
                    }
                    if (isBanner != null) {
                        req.query("isBanner", String.valueOf(isBanner));
                    }

                    JsonNode root = executeJson(req);
                    Map<String, String> ackById = parseUserStatuses(root.path("userStatuses"));
                    JsonNode itemsNode = root.path("items");
                    String keyword = StringUtils.isNotBlank(search) ? search.trim().toLowerCase(Locale.ROOT) : "";

                    if (itemsNode.isArray()) {
                        for (JsonNode node : itemsNode) {
                            Map<String, Object> item = mapAnnouncementSummary(node, ackById);
                            if (StringUtils.isNotBlank(keyword) && !matchesKeyword(item, keyword)) {
                                continue;
                            }
                            announcements.add(item);

                            String state = String.valueOf(item.get("lifecycleState"));
                            String type = String.valueOf(item.get("announcementType"));
                            boolean acked = Boolean.TRUE.equals(item.get("acknowledged"));
                            boolean banner = Boolean.TRUE.equals(item.get("isBanner"));

                            if ("ACTIVE".equalsIgnoreCase(state)) {
                                activeCount++;
                            }
                            if ("ACTION_REQUIRED".equalsIgnoreCase(type) || "ACTION_RECOMMENDED".equalsIgnoreCase(type)) {
                                actionRequiredCount++;
                            }
                            if (type.startsWith("EMERGENCY") || "PRODUCTION_EVENT_NOTIFICATION".equalsIgnoreCase(type)) {
                                emergencyCount++;
                            }
                            if (!acked) {
                                unreadCount++;
                            }
                            if (banner) {
                                bannerCount++;
                            }
                        }
                    }
                } catch (Exception e) {
                    announcementsWarning = simplifyError(e);
                    log.warn("读取 OCI 公告列表失败 tenantId={}: {}", tenantId, e.getMessage());
                }

                // 2. 拉取公告通知订阅列表（非阻塞）
                List<Map<String, Object>> subscriptions = new ArrayList<>();
                String subscriptionsWarning = null;
                try {
                    HttpRequest subReq = client.createRequest(Method.GET)
                            .appendPathPart(API_VERSION)
                            .appendPathPart("announcementSubscriptions")
                            .query("compartmentId", compartmentId)
                            .query("limit", "50")
                            .header("Accept", "application/json");
                    JsonNode subRoot = executeJson(subReq);
                    JsonNode subItems = subRoot.path("items");
                    if (subItems.isArray()) {
                        for (JsonNode sub : subItems) {
                            subscriptions.add(mapSubscriptionSummary(sub));
                        }
                    }
                } catch (Exception e) {
                    subscriptionsWarning = simplifyError(e);
                    log.debug("读取 OCI 公告订阅跳过 tenantId={}: {}", tenantId, e.getMessage());
                }

                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("total", announcements.size());
                summary.put("activeCount", activeCount);
                summary.put("actionRequiredCount", actionRequiredCount);
                summary.put("emergencyCount", emergencyCount);
                summary.put("unreadCount", unreadCount);
                summary.put("bannerCount", bannerCount);
                summary.put("subscriptionCount", subscriptions.size());

                result.put("summary", summary);
                result.put("announcements", announcements);
                result.put("subscriptions", subscriptions);
                if (announcementsWarning != null) {
                    result.put("announcementsWarning", announcementsWarning);
                }
                if (subscriptionsWarning != null) {
                    result.put("subscriptionsWarning", subscriptionsWarning);
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("初始化公告服务客户端失败: " + simplifyError(e), e);
            }
            return result;
        });
    }

    /**
     * 查询单条公告完整详情（含详细正文、受影响资源与当前用户已读状态）。
     */
    public Map<String, Object> getAnnouncementDetail(Long tenantId, String announcementId) {
        if (StringUtils.isBlank(announcementId)) {
            throw new IllegalArgumentException("公告 ID 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String region = resolveTargetRegion(tenant, provider);
            String baseEndpoint = buildAnnouncementsEndpoint(region);
            String trimmedId = announcementId.trim();

            try (HttpClient client = createSignedClient(provider, baseEndpoint)) {
                HttpRequest req = client.createRequest(Method.GET)
                        .appendPathPart(API_VERSION)
                        .appendPathPart("announcements")
                        .appendPathPart(trimmedId)
                        .header("Accept", "application/json");
                JsonNode detailNode = executeJson(req);

                String timeAcknowledged = "";
                try {
                    HttpRequest statusReq = client.createRequest(Method.GET)
                            .appendPathPart(API_VERSION)
                            .appendPathPart("announcements")
                            .appendPathPart(trimmedId)
                            .appendPathPart("userStatus")
                            .header("Accept", "application/json");
                    JsonNode statusNode = executeJson(statusReq);
                    timeAcknowledged = text(statusNode, "timeAcknowledged");
                } catch (Exception e) {
                    log.debug("读取公告已读状态跳过 id={}: {}", trimmedId, e.getMessage());
                }

                Map<String, String> ackMap = StringUtils.isNotBlank(timeAcknowledged)
                        ? Collections.singletonMap(trimmedId, timeAcknowledged)
                        : Collections.<String, String>emptyMap();
                Map<String, Object> detail = mapAnnouncementSummary(detailNode, ackMap);
                detail.put("description", text(detailNode, "description"));
                detail.put("additionalInformation", text(detailNode, "additionalInformation"));

                List<Map<String, Object>> resources = new ArrayList<>();
                JsonNode resNode = detailNode.path("affectedResources");
                if (resNode.isArray()) {
                    for (JsonNode r : resNode) {
                        Map<String, Object> rm = new LinkedHashMap<>();
                        rm.put("resourceId", text(r, "resourceId"));
                        rm.put("resourceName", text(r, "resourceName"));
                        rm.put("region", text(r, "region"));
                        List<String> props = new ArrayList<>();
                        JsonNode addProps = r.path("additionalProperties");
                        if (addProps.isArray()) {
                            for (JsonNode p : addProps) {
                                String k = text(p, "name");
                                String v = text(p, "value");
                                if (StringUtils.isNotBlank(k) || StringUtils.isNotBlank(v)) {
                                    props.add(k + ": " + v);
                                }
                            }
                        }
                        rm.put("additionalProperties", props);
                        resources.add(rm);
                    }
                }
                detail.put("affectedResources", resources);
                return detail;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("查询公告详情失败: " + simplifyError(e), e);
            }
        });
    }

    /**
     * 将指定公告标记为当前 API 用户已读 / 已确认（UpdateAnnouncementUserStatus）。
     */
    public Map<String, Object> acknowledgeAnnouncement(Long tenantId, String announcementId) {
        if (StringUtils.isBlank(announcementId)) {
            throw new IllegalArgumentException("公告 ID 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = OciUtils.getProvider(tenant);
            String region = resolveTargetRegion(tenant, provider);
            String baseEndpoint = buildAnnouncementsEndpoint(region);
            String trimmedId = announcementId.trim();
            String nowIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC));

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userStatusAnnouncementId", trimmedId);
            payload.put("userId", provider.getUserId());
            payload.put("timeAcknowledged", nowIso);

            try (HttpClient client = createSignedClient(provider, baseEndpoint)) {
                String jsonBody = MAPPER.writeValueAsString(payload);
                HttpRequest req = client.createRequest(Method.PUT)
                        .appendPathPart(API_VERSION)
                        .appendPathPart("announcements")
                        .appendPathPart(trimmedId)
                        .appendPathPart("userStatus")
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/json")
                        .body(jsonBody);
                executeJson(req);

                Map<String, Object> res = new LinkedHashMap<>();
                res.put("announcementId", trimmedId);
                res.put("acknowledged", Boolean.TRUE);
                res.put("timeAcknowledged", nowIso);
                return res;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("标记公告已读失败: " + simplifyError(e), e);
            }
        });
    }

    private HttpClient createSignedClient(SimpleAuthenticationDetailsProvider provider, String baseUri) {
        RequestSigner signer = DefaultRequestSigner.createRequestSigner(provider);
        Map<SigningStrategy, RequestSigner> signers = new EnumMap<>(SigningStrategy.class);
        signers.put(SigningStrategy.STANDARD, signer);
        signers.put(SigningStrategy.EXCLUDE_BODY, DefaultRequestSigner.createRequestSigner(provider, SigningStrategy.EXCLUDE_BODY));

        HttpClientBuilder builder = HttpProvider.getDefault().newBuilder()
                .baseUri(baseUri)
                .property(StandardClientProperties.CONNECT_TIMEOUT, Duration.ofSeconds(15))
                .property(StandardClientProperties.READ_TIMEOUT, Duration.ofSeconds(30))
                .property(StandardClientProperties.BUFFER_REQUEST, Boolean.TRUE)
                .registerRequestInterceptor(Priorities.AUTHENTICATION, new AuthnClientFilter(signer, signers));

        ClientConfigurator proxyConfigurator = ProxyContext.get();
        if (proxyConfigurator != null) {
            proxyConfigurator.customizeClient(builder);
        }
        return builder.build();
    }

    private JsonNode executeJson(HttpRequest request) throws Exception {
        try (HttpResponse response = request.execute().toCompletableFuture().get()) {
            int status = response.status();
            String body = response.textBody().toCompletableFuture().get();
            if (status >= 200 && status < 300) {
                if (StringUtils.isBlank(body)) {
                    return MAPPER.createObjectNode();
                }
                return MAPPER.readTree(body);
            }
            String errMsg = extractErrorMessage(body, status);
            throw new IllegalStateException("OCI API (" + status + "): " + errMsg);
        }
    }

    private String extractErrorMessage(String body, int status) {
        if (StringUtils.isBlank(body)) {
            return "HTTP " + status;
        }
        try {
            JsonNode err = MAPPER.readTree(body);
            String code = text(err, "code");
            String msg = text(err, "message");
            if (StringUtils.isNotBlank(msg)) {
                return StringUtils.isNotBlank(code) ? (code + " - " + msg) : msg;
            }
        } catch (Exception ignored) {
            // Fall through to raw snippet
        }
        return body.length() > 220 ? body.substring(0, 220) + "..." : body;
    }

    private Map<String, String> parseUserStatuses(JsonNode statusesNode) {
        Map<String, String> map = new HashMap<>();
        if (statusesNode != null && statusesNode.isArray()) {
            for (JsonNode node : statusesNode) {
                String id = text(node, "userStatusAnnouncementId");
                if (StringUtils.isBlank(id)) {
                    id = text(node, "announcementId");
                }
                String timeAck = text(node, "timeAcknowledged");
                if (StringUtils.isNotBlank(id) && StringUtils.isNotBlank(timeAck)) {
                    map.put(id, timeAck);
                }
            }
        }
        return map;
    }

    private Map<String, Object> mapAnnouncementSummary(JsonNode node, Map<String, String> ackById) {
        String id = text(node, "id");
        String timeAck = ackById.getOrDefault(id, "");

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("referenceTicketNumber", text(node, "referenceTicketNumber"));
        map.put("summary", text(node, "summary"));
        map.put("announcementType", text(node, "announcementType"));
        map.put("lifecycleState", text(node, "lifecycleState"));
        map.put("isBanner", node.path("isBanner").asBoolean(false));
        map.put("timeOneTitle", text(node, "timeOneTitle"));
        map.put("timeOneType", text(node, "timeOneType"));
        map.put("timeOneValue", text(node, "timeOneValue"));
        map.put("timeTwoTitle", text(node, "timeTwoTitle"));
        map.put("timeTwoType", text(node, "timeTwoType"));
        map.put("timeTwoValue", text(node, "timeTwoValue"));
        map.put("timeCreated", text(node, "timeCreated"));
        map.put("timeUpdated", text(node, "timeUpdated"));
        map.put("environmentName", text(node, "environmentName"));
        map.put("platformType", text(node, "platformType"));
        map.put("chainId", text(node, "chainId"));
        map.put("services", readStringArray(node.path("services")));
        map.put("affectedRegions", readStringArray(node.path("affectedRegions")));
        map.put("acknowledged", StringUtils.isNotBlank(timeAck));
        map.put("timeAcknowledged", timeAck);
        return map;
    }

    private Map<String, Object> mapSubscriptionSummary(JsonNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", text(node, "id"));
        map.put("displayName", text(node, "displayName"));
        map.put("description", text(node, "description"));
        map.put("lifecycleState", text(node, "lifecycleState"));
        map.put("onsTopicId", text(node, "onsTopicId"));
        map.put("preferredLanguage", text(node, "preferredLanguage"));
        map.put("preferredTimeZone", text(node, "preferredTimeZone"));
        map.put("timeCreated", text(node, "timeCreated"));
        map.put("timeUpdated", text(node, "timeUpdated"));

        int filterGroupsCount = 0;
        JsonNode fg = node.path("filterGroups");
        if (fg.isObject()) {
            Iterator<String> names = fg.fieldNames();
            while (names.hasNext()) {
                names.next();
                filterGroupsCount++;
            }
        }
        map.put("filterGroupsCount", filterGroupsCount);
        return map;
    }

    @SuppressWarnings("unchecked")
    private boolean matchesKeyword(Map<String, Object> item, String kw) {
        if (String.valueOf(item.get("summary")).toLowerCase(Locale.ROOT).contains(kw)) return true;
        if (String.valueOf(item.get("referenceTicketNumber")).toLowerCase(Locale.ROOT).contains(kw)) return true;
        if (String.valueOf(item.get("announcementType")).toLowerCase(Locale.ROOT).contains(kw)) return true;
        List<String> services = (List<String>) item.get("services");
        if (services != null) {
            for (String s : services) {
                if (s != null && s.toLowerCase(Locale.ROOT).contains(kw)) return true;
            }
        }
        List<String> regions = (List<String>) item.get("affectedRegions");
        if (regions != null) {
            for (String r : regions) {
                if (r != null && r.toLowerCase(Locale.ROOT).contains(kw)) return true;
            }
        }
        return false;
    }

    private List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode el : node) {
            String val = el.asText("").trim();
            if (StringUtils.isNotBlank(val)) {
                list.add(val);
            }
        }
        return list;
    }

    private String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.isNull()) {
            return "";
        }
        return child.asText("").trim();
    }

    private Tenant loadOciTenant(Long tenantId) {
        if (tenantId == null || tenantId <= 0) {
            throw new IllegalArgumentException("无效的租户 ID");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("未找到对应租户"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("仅 OCI 租户支持公告管理查询");
        }
        return tenant;
    }

    private String resolveTargetRegion(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        if (StringUtils.isNotBlank(tenant.getRegionEn())) {
            return tenant.getRegionEn().trim();
        }
        String code = RegionEnum.getCodeByName(tenant.getRegion());
        if (StringUtils.isNotBlank(code)) {
            return code;
        }
        if (StringUtils.isNotBlank(tenant.getRegion()) && tenant.getRegion().matches("^[a-z]{2}-[a-z0-9]+-\\d+$")) {
            return tenant.getRegion().trim();
        }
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
            log.debug("公告服务解析主区域回退默认 tenantId={}: {}", tenant.getId(), e.getMessage());
        }
        return "us-ashburn-1";
    }

    private String buildAnnouncementsEndpoint(String regionId) {
        String sld = "oraclecloud.com";
        try {
            Region r = Region.fromRegionCodeOrId(regionId);
            if (r != null && r.getRealm() != null && StringUtils.isNotBlank(r.getRealm().getSecondLevelDomain())) {
                sld = r.getRealm().getSecondLevelDomain();
            }
        } catch (Exception ignored) {
            // Keep default commercial realm domain
        }
        return "https://announcements." + regionId + ".oci." + sld;
    }

    private String safeText(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private String simplifyError(Exception e) {
        String msg = e.getMessage();
        if (StringUtils.isBlank(msg)) {
            return e.getClass().getSimpleName();
        }
        int idx = msg.indexOf(" (opc-request-id");
        if (idx > 0) {
            msg = msg.substring(0, idx);
        }
        return msg.length() > 220 ? msg.substring(0, 220) + "..." : msg;
    }
}
