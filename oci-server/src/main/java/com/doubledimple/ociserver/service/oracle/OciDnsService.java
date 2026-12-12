package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.dns.Dns;
import com.oracle.bmc.dns.DnsClient;
import com.oracle.bmc.dns.model.CreateZoneDetails;
import com.oracle.bmc.dns.model.Nameserver;
import com.oracle.bmc.dns.model.PatchZoneRecordsDetails;
import com.oracle.bmc.dns.model.Record;
import com.oracle.bmc.dns.model.RecordOperation;
import com.oracle.bmc.dns.model.Scope;
import com.oracle.bmc.dns.model.Zone;
import com.oracle.bmc.dns.model.ZoneSummary;
import com.oracle.bmc.dns.requests.CreateZoneRequest;
import com.oracle.bmc.dns.requests.DeleteZoneRequest;
import com.oracle.bmc.dns.requests.GetZoneRecordsRequest;
import com.oracle.bmc.dns.requests.GetZoneRequest;
import com.oracle.bmc.dns.requests.ListZonesRequest;
import com.oracle.bmc.dns.requests.PatchZoneRecordsRequest;
import com.oracle.bmc.dns.responses.CreateZoneResponse;
import com.oracle.bmc.dns.responses.GetZoneRecordsResponse;
import com.oracle.bmc.dns.responses.GetZoneResponse;
import com.oracle.bmc.dns.responses.ListZonesResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI DNS 托管区域（Zones）与解析记录（RRSet）管理服务：
 * - 查询、创建与删除公网 DNS 区域（Primary Global Zone），展示权威 NS 服务器列表
 * - 查看区域下全部解析记录（A / AAAA / CNAME / TXT / MX / NS / SRV / CAA），支持快速增删
 */
@Slf4j
@Service
public class OciDnsService {

    private static final Pattern DOMAIN_PATTERN = Pattern.compile(
            "^(?=.{1,253}$)(?!-)([A-Za-z0-9_-]{1,63}\\.)+[A-Za-z]{2,63}\\.?$");
    private static final Set<String> ALLOWED_RTYPES = new HashSet<>(Arrays.asList(
            "A", "AAAA", "CNAME", "TXT", "MX", "NS", "SRV", "CAA", "PTR"));

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Dns> dnsClientFactory;

    @Autowired
    public OciDnsService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> DnsClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciDnsService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Dns> dnsClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.dnsClientFactory = dnsClientFactory;
    }

    public Map<String, Object> listZones(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        return withDnsClient(tenant, client -> {
            List<ZoneSummary> raw = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListZonesResponse resp = client.listZones(
                        ListZonesRequest.builder()
                                .compartmentId(tenancyId)
                                .scope(Scope.Global)
                                .limit(50L)
                                .page(page)
                                .build());
                if (resp != null && resp.getItems() != null) {
                    raw.addAll(resp.getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
                guard++;
            } while (StringUtils.isNotBlank(page) && guard < 10);

            List<Map<String, Object>> zones = new ArrayList<>();
            int activeCount = 0;
            for (ZoneSummary z : raw) {
                String state = z.getLifecycleState() != null ? z.getLifecycleState().getValue() : "UNKNOWN";
                if ("DELETED".equalsIgnoreCase(state)) {
                    continue;
                }
                if ("ACTIVE".equalsIgnoreCase(state)) {
                    activeCount++;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", z.getId());
                row.put("name", z.getName());
                row.put("zoneType", z.getZoneType() != null ? z.getZoneType().getValue() : "PRIMARY");
                row.put("scope", z.getScope() != null ? z.getScope().getValue() : "GLOBAL");
                row.put("lifecycleState", state);
                row.put("serial", z.getSerial());
                row.put("version", z.getVersion());
                row.put("isProtected", Boolean.TRUE.equals(z.getIsProtected()));
                row.put("timeCreated", formatDate(z.getTimeCreated()));
                zones.add(row);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("region", tenant.getRegion());
            result.put("totalCount", zones.size());
            result.put("activeCount", activeCount);
            result.put("zones", zones);
            return result;
        });
    }

    public Map<String, Object> getZoneRecords(
            Long tenantId,
            String zoneNameOrId,
            String rtypeFilter,
            String domainKeyword) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String zoneRef = requireText(zoneNameOrId, "zoneNameOrId 不能为空");

        return withDnsClient(tenant, client -> {
            List<String> nameservers = new ArrayList<>();
            String zoneName = zoneRef;
            String zoneId = zoneRef;
            try {
                GetZoneResponse zoneResp = client.getZone(
                        GetZoneRequest.builder()
                                .zoneNameOrId(zoneRef)
                                .compartmentId(tenancyId)
                                .scope(Scope.Global)
                                .build());
                Zone z = zoneResp != null ? zoneResp.getZone() : null;
                if (z != null) {
                    zoneName = StringUtils.defaultIfBlank(z.getName(), zoneRef);
                    zoneId = StringUtils.defaultIfBlank(z.getId(), zoneRef);
                    if (z.getNameservers() != null) {
                        for (Nameserver ns : z.getNameservers()) {
                            if (ns != null && StringUtils.isNotBlank(ns.getHostname())) {
                                nameservers.add(ns.getHostname());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取 DNS Zone 详情失败 zone={}: {}", zoneRef, e.getMessage());
            }

            List<Record> rawRecords = new ArrayList<>();
            String page = null;
            int guard = 0;
            String normalizedRtype = StringUtils.trimToNull(rtypeFilter);
            if ("ALL".equalsIgnoreCase(normalizedRtype)) {
                normalizedRtype = null;
            }
            String normalizedKeyword = StringUtils.trimToNull(domainKeyword);

            do {
                GetZoneRecordsRequest.Builder req = GetZoneRecordsRequest.builder()
                        .zoneNameOrId(zoneRef)
                        .compartmentId(tenancyId)
                        .scope(Scope.Global)
                        .limit(100L)
                        .page(page);
                if (normalizedRtype != null) {
                    req.rtype(normalizedRtype.toUpperCase(Locale.ROOT));
                }
                if (normalizedKeyword != null) {
                    req.domainContains(normalizedKeyword);
                }
                GetZoneRecordsResponse resp = client.getZoneRecords(req.build());
                if (resp != null && resp.getRecordCollection() != null
                        && resp.getRecordCollection().getItems() != null) {
                    rawRecords.addAll(resp.getRecordCollection().getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
                guard++;
            } while (StringUtils.isNotBlank(page) && guard < 10);

            List<Map<String, Object>> records = new ArrayList<>();
            for (Record r : rawRecords) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("domain", r.getDomain());
                row.put("rtype", r.getRtype());
                row.put("ttl", r.getTtl());
                row.put("rdata", r.getRdata());
                row.put("recordHash", r.getRecordHash());
                row.put("rrsetVersion", r.getRrsetVersion());
                row.put("isProtected", Boolean.TRUE.equals(r.getIsProtected()));
                records.add(row);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("zoneId", zoneId);
            result.put("zoneName", zoneName);
            result.put("nameservers", nameservers);
            result.put("totalRecords", records.size());
            result.put("records", records);
            return result;
        });
    }

    public Map<String, Object> createZone(Long tenantId, String zoneName) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String cleaned = stripTrailingDot(requireText(zoneName, "域名（Zone Name）不能为空").toLowerCase(Locale.ROOT));
        if (!DOMAIN_PATTERN.matcher(cleaned).matches()) {
            throw new IllegalArgumentException("域名格式不正确，请输入合法的根域名，例如 example.com");
        }

        return withDnsClient(tenant, client -> {
            CreateZoneDetails details = CreateZoneDetails.builder()
                    .name(cleaned)
                    .compartmentId(tenancyId)
                    .zoneType(CreateZoneDetails.ZoneType.Primary)
                    .scope(Scope.Global)
                    .build();
            CreateZoneResponse resp = client.createZone(
                    CreateZoneRequest.builder()
                            .compartmentId(tenancyId)
                            .scope(Scope.Global)
                            .createZoneDetails(details)
                            .build());
            Zone created = resp != null ? resp.getZone() : null;
            List<String> nsList = new ArrayList<>();
            if (created != null && created.getNameservers() != null) {
                for (Nameserver ns : created.getNameservers()) {
                    if (ns != null && StringUtils.isNotBlank(ns.getHostname())) {
                        nsList.add(ns.getHostname());
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created != null ? created.getId() : null);
            out.put("name", created != null ? created.getName() : cleaned);
            out.put("nameservers", nsList);
            out.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "CREATING");
            return out;
        });
    }

    public void deleteZone(Long tenantId, String zoneNameOrId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String zoneRef = requireText(zoneNameOrId, "zoneNameOrId 不能为空");

        withDnsClient(tenant, client -> {
            client.deleteZone(DeleteZoneRequest.builder()
                    .zoneNameOrId(zoneRef)
                    .compartmentId(tenancyId)
                    .scope(Scope.Global)
                    .build());
            return null;
        });
    }

    public Map<String, Object> addRecord(
            Long tenantId,
            String zoneNameOrId,
            String zoneName,
            String domain,
            String rtype,
            Integer ttl,
            String rdata) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String zoneRef = requireText(zoneNameOrId, "zoneNameOrId 不能为空");
        String normalizedType = requireText(rtype, "记录类型不能为空").toUpperCase(Locale.ROOT);
        if (!ALLOWED_RTYPES.contains(normalizedType)) {
            throw new IllegalArgumentException("不支持的记录类型：" + normalizedType);
        }
        String normalizedRdata = requireText(rdata, "记录值（RDATA）不能为空");
        int resolvedTtl = ttl != null ? ttl : 300;
        if (resolvedTtl < 30 || resolvedTtl > 86400) {
            throw new IllegalArgumentException("TTL 必须在 30-86400 秒之间");
        }

        String baseZone = stripTrailingDot(StringUtils.defaultIfBlank(zoneName, zoneRef).trim().toLowerCase(Locale.ROOT));
        String fqdn = resolveFqdn(domain, baseZone);

        RecordOperation op = RecordOperation.builder()
                .domain(fqdn)
                .rtype(normalizedType)
                .ttl(resolvedTtl)
                .rdata(normalizedRdata)
                .operation(RecordOperation.Operation.Add)
                .build();

        return withDnsClient(tenant, client -> {
            client.patchZoneRecords(PatchZoneRecordsRequest.builder()
                    .zoneNameOrId(zoneRef)
                    .compartmentId(tenancyId)
                    .scope(Scope.Global)
                    .patchZoneRecordsDetails(PatchZoneRecordsDetails.builder()
                            .items(Collections.singletonList(op))
                            .build())
                    .build());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("domain", fqdn);
            out.put("rtype", normalizedType);
            out.put("ttl", resolvedTtl);
            out.put("rdata", normalizedRdata);
            return out;
        });
    }

    public void deleteRecord(
            Long tenantId,
            String zoneNameOrId,
            String domain,
            String rtype,
            String rdata,
            String recordHash) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);
        String zoneRef = requireText(zoneNameOrId, "zoneNameOrId 不能为空");
        String fqdn = requireText(domain, "记录域名不能为空");
        String normalizedType = requireText(rtype, "记录类型不能为空").toUpperCase(Locale.ROOT);
        if (StringUtils.isBlank(recordHash) && StringUtils.isBlank(rdata)) {
            throw new IllegalArgumentException("必须提供 recordHash 或 rdata 以定位待删除记录");
        }

        RecordOperation.Builder opBuilder = RecordOperation.builder()
                .domain(fqdn)
                .rtype(normalizedType)
                .operation(RecordOperation.Operation.Remove);
        if (StringUtils.isNotBlank(recordHash)) {
            opBuilder.recordHash(recordHash.trim());
        } else {
            opBuilder.rdata(rdata.trim());
        }

        withDnsClient(tenant, client -> {
            client.patchZoneRecords(PatchZoneRecordsRequest.builder()
                    .zoneNameOrId(zoneRef)
                    .compartmentId(tenancyId)
                    .scope(Scope.Global)
                    .patchZoneRecordsDetails(PatchZoneRecordsDetails.builder()
                            .items(Collections.singletonList(opBuilder.build()))
                            .build())
                    .build());
            return null;
        });
    }

    static String resolveFqdn(String rawDomain, String zoneName) {
        String d = stripTrailingDot(StringUtils.trimToEmpty(rawDomain).toLowerCase(Locale.ROOT));
        String z = stripTrailingDot(StringUtils.trimToEmpty(zoneName).toLowerCase(Locale.ROOT));
        if (d.isEmpty() || "@".equals(d)) {
            return z;
        }
        if (d.equals(z) || d.endsWith("." + z)) {
            return d;
        }
        return d + "." + z;
    }

    private static String stripTrailingDot(String val) {
        if (val == null) return "";
        String s = val.trim();
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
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

    private <T> T withDnsClient(Tenant tenant, Function<Dns, T> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Dns client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = dnsClientFactory.apply(provider);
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
