package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.database.Database;
import com.oracle.bmc.database.DatabaseClient;
import com.oracle.bmc.database.model.AutonomousDatabase;
import com.oracle.bmc.database.model.AutonomousDatabaseConnectionStrings;
import com.oracle.bmc.database.model.AutonomousDatabaseConnectionUrls;
import com.oracle.bmc.database.model.AutonomousDatabaseSummary;
import com.oracle.bmc.database.model.CreateAutonomousDatabaseBase;
import com.oracle.bmc.database.model.CreateAutonomousDatabaseDetails;
import com.oracle.bmc.database.requests.CreateAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.DeleteAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.ListAutonomousDatabasesRequest;
import com.oracle.bmc.database.requests.RestartAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.StartAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.StopAutonomousDatabaseRequest;
import com.oracle.bmc.database.responses.CreateAutonomousDatabaseResponse;
import com.oracle.bmc.database.responses.ListAutonomousDatabasesResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI Autonomous Database (Always Free 自治数据库) 管理服务：
 * - 查询当前区域所有自治数据库（ATP / ADW / JSON / APEX），直观展示 Always Free 标识与防回收截止时间
 * - 一键创建 Always Free 自治数据库（默认 2 ECPU + 20 GB 存储，每账号可享 2 个免费库）
 * - 支持在线启停、重启、查看 SQL Developer Web / APEX 入口与连接串，以及安全终止
 */
@Slf4j
@Service
public class OciAutonomousDbService {

    private static final Pattern DB_NAME_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9]{0,13}$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Database> dbClientFactory;

    @Autowired
    public OciAutonomousDbService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> DatabaseClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciAutonomousDbService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Database> dbClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.dbClientFactory = dbClientFactory;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        return withDbClient(tenant, client -> {
            List<AutonomousDatabaseSummary> raw = new ArrayList<>();
            String page = null;
            int guard = 0;
            do {
                ListAutonomousDatabasesResponse resp = client.listAutonomousDatabases(
                        ListAutonomousDatabasesRequest.builder()
                                .compartmentId(tenancyId)
                                .limit(50)
                                .page(page)
                                .build());
                if (resp != null && resp.getItems() != null) {
                    raw.addAll(resp.getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
                guard++;
            } while (StringUtils.isNotBlank(page) && guard < 10);

            List<Map<String, Object>> databases = new ArrayList<>();
            int availableCount = 0;
            int stoppedCount = 0;
            int freeTierCount = 0;

            for (AutonomousDatabaseSummary item : raw) {
                String state = item.getLifecycleState() != null
                        ? item.getLifecycleState().getValue() : "UNKNOWN";
                if ("TERMINATED".equalsIgnoreCase(state)) {
                    continue;
                }
                if ("AVAILABLE".equalsIgnoreCase(state)) {
                    availableCount++;
                } else if ("STOPPED".equalsIgnoreCase(state)) {
                    stoppedCount++;
                }
                if (Boolean.TRUE.equals(item.getIsFreeTier())) {
                    freeTierCount++;
                }
                databases.add(mapDatabaseSummary(item));
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("region", tenant.getRegion());
            result.put("totalCount", databases.size());
            result.put("availableCount", availableCount);
            result.put("stoppedCount", stoppedCount);
            result.put("freeTierCount", freeTierCount);
            result.put("databases", databases);
            return result;
        });
    }

    public Map<String, Object> createDatabase(
            Long tenantId,
            String displayName,
            String dbName,
            String dbWorkload,
            String adminPassword,
            Boolean isFreeTier,
            Boolean isMtlsConnectionRequired,
            String dbVersion) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String tenancyId = requireTenancyId(tenant);

        String trimmedDisplay = StringUtils.trimToNull(displayName);
        if (trimmedDisplay == null) {
            throw new IllegalArgumentException("数据库显示名称不能为空");
        }
        String trimmedDbName = StringUtils.trimToNull(dbName);
        if (trimmedDbName == null || !DB_NAME_PATTERN.matcher(trimmedDbName).matches()) {
            throw new IllegalArgumentException("数据库名（dbName）必须以字母开头，仅含字母数字且不超过 14 位");
        }
        validateAdminPassword(adminPassword);

        CreateAutonomousDatabaseBase.DbWorkload parsedWorkload = parseWorkload(dbWorkload);
        boolean freeTier = isFreeTier == null || isFreeTier;
        boolean requireMtls = isMtlsConnectionRequired == null || isMtlsConnectionRequired;

        CreateAutonomousDatabaseDetails.Builder builder = CreateAutonomousDatabaseDetails.builder()
                .compartmentId(tenancyId)
                .displayName(trimmedDisplay)
                .dbName(trimmedDbName)
                .dbWorkload(parsedWorkload)
                .adminPassword(adminPassword)
                .isFreeTier(freeTier)
                .computeModel(CreateAutonomousDatabaseBase.ComputeModel.Ecpu)
                .computeCount(2.0f)
                .dataStorageSizeInGBs(20)
                .licenseModel(CreateAutonomousDatabaseBase.LicenseModel.LicenseIncluded)
                .isMtlsConnectionRequired(requireMtls);
        if (StringUtils.isNotBlank(dbVersion)) {
            builder.dbVersion(dbVersion.trim());
        }

        return withDbClient(tenant, client -> {
            CreateAutonomousDatabaseResponse resp = client.createAutonomousDatabase(
                    CreateAutonomousDatabaseRequest.builder()
                            .createAutonomousDatabaseDetails(builder.build())
                            .build());
            AutonomousDatabase created = resp != null ? resp.getAutonomousDatabase() : null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", created != null ? created.getId() : null);
            out.put("displayName", created != null ? created.getDisplayName() : trimmedDisplay);
            out.put("dbName", created != null ? created.getDbName() : trimmedDbName);
            out.put("isFreeTier", freeTier);
            out.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "PROVISIONING");
            out.put("workRequestId", resp != null ? resp.getOpcWorkRequestId() : null);
            return out;
        });
    }

    public void startDatabase(Long tenantId, String autonomousDatabaseId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String id = requireText(autonomousDatabaseId, "autonomousDatabaseId 不能为空");
        withDbClient(tenant, client -> {
            client.startAutonomousDatabase(StartAutonomousDatabaseRequest.builder()
                    .autonomousDatabaseId(id)
                    .build());
            return null;
        });
    }

    public void stopDatabase(Long tenantId, String autonomousDatabaseId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String id = requireText(autonomousDatabaseId, "autonomousDatabaseId 不能为空");
        withDbClient(tenant, client -> {
            client.stopAutonomousDatabase(StopAutonomousDatabaseRequest.builder()
                    .autonomousDatabaseId(id)
                    .build());
            return null;
        });
    }

    public void restartDatabase(Long tenantId, String autonomousDatabaseId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String id = requireText(autonomousDatabaseId, "autonomousDatabaseId 不能为空");
        withDbClient(tenant, client -> {
            client.restartAutonomousDatabase(RestartAutonomousDatabaseRequest.builder()
                    .autonomousDatabaseId(id)
                    .build());
            return null;
        });
    }

    public void deleteDatabase(Long tenantId, String autonomousDatabaseId) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String id = requireText(autonomousDatabaseId, "autonomousDatabaseId 不能为空");
        withDbClient(tenant, client -> {
            client.deleteAutonomousDatabase(DeleteAutonomousDatabaseRequest.builder()
                    .autonomousDatabaseId(id)
                    .build());
            return null;
        });
    }

    private Map<String, Object> mapDatabaseSummary(AutonomousDatabaseSummary item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", item.getId());
        out.put("displayName", StringUtils.defaultString(item.getDisplayName()));
        out.put("dbName", StringUtils.defaultString(item.getDbName()));
        out.put("dbWorkload", item.getDbWorkload() != null ? item.getDbWorkload().getValue() : "OLTP");
        out.put("dbVersion", StringUtils.defaultString(item.getDbVersion()));
        out.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "UNKNOWN");
        out.put("lifecycleDetails", StringUtils.defaultString(item.getLifecycleDetails()));
        out.put("isFreeTier", Boolean.TRUE.equals(item.getIsFreeTier()));
        out.put("computeModel", item.getComputeModel() != null ? item.getComputeModel().getValue() : "ECPU");
        out.put("computeCount", item.getComputeCount() != null ? item.getComputeCount()
                : (item.getCpuCoreCount() != null ? item.getCpuCoreCount().floatValue() : null));
        out.put("dataStorageSizeInGBs", item.getDataStorageSizeInGBs() != null
                ? item.getDataStorageSizeInGBs()
                : (item.getDataStorageSizeInTBs() != null ? item.getDataStorageSizeInTBs() * 1024 : null));
        out.put("usedDataStorageSizeInGBs", item.getUsedDataStorageSizeInGBs());
        out.put("isMtlsConnectionRequired", !Boolean.FALSE.equals(item.getIsMtlsConnectionRequired()));
        out.put("serviceConsoleUrl", item.getServiceConsoleUrl());
        out.put("timeReclamationOfFreeAutonomousDatabase", formatDate(item.getTimeReclamationOfFreeAutonomousDatabase()));
        out.put("timeDeletionOfFreeAutonomousDatabase", formatDate(item.getTimeDeletionOfFreeAutonomousDatabase()));
        out.put("timeCreated", formatDate(item.getTimeCreated()));

        AutonomousDatabaseConnectionUrls urls = item.getConnectionUrls();
        if (urls != null) {
            out.put("sqlDevWebUrl", urls.getSqlDevWebUrl());
            out.put("apexUrl", urls.getApexUrl());
            out.put("ordsUrl", urls.getOrdsUrl());
            out.put("mongoDbUrl", urls.getMongoDbUrl());
        }

        Map<String, String> connMap = new LinkedHashMap<>();
        AutonomousDatabaseConnectionStrings cs = item.getConnectionStrings();
        if (cs != null) {
            if (StringUtils.isNotBlank(cs.getHigh())) connMap.put("high", cs.getHigh());
            if (StringUtils.isNotBlank(cs.getMedium())) connMap.put("medium", cs.getMedium());
            if (StringUtils.isNotBlank(cs.getLow())) connMap.put("low", cs.getLow());
        }
        out.put("connectionStrings", connMap);
        return out;
    }

    static CreateAutonomousDatabaseBase.DbWorkload parseWorkload(String raw) {
        String val = StringUtils.trimToEmpty(raw).toUpperCase(Locale.ROOT);
        if (val.isEmpty() || "OLTP".equals(val) || "ATP".equals(val)) {
            return CreateAutonomousDatabaseBase.DbWorkload.Oltp;
        }
        if ("DW".equals(val) || "ADW".equals(val)) {
            return CreateAutonomousDatabaseBase.DbWorkload.Dw;
        }
        if ("AJD".equals(val) || "JSON".equals(val)) {
            return CreateAutonomousDatabaseBase.DbWorkload.Ajd;
        }
        if ("APEX".equals(val)) {
            return CreateAutonomousDatabaseBase.DbWorkload.Apex;
        }
        throw new IllegalArgumentException("不支持的工作负载类型，仅支持 OLTP / DW / AJD / APEX");
    }

    static void validateAdminPassword(String password) {
        if (password == null || password.length() < 12 || password.length() > 30) {
            throw new IllegalArgumentException("ADMIN 密码长度必须在 12-30 位之间");
        }
        if (password.contains("\"") || password.toLowerCase(Locale.ROOT).contains("admin")) {
            throw new IllegalArgumentException("ADMIN 密码不能包含双引号或 'admin' 字样");
        }
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasDigit = false;
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (Character.isUpperCase(c)) hasUpper = true;
            else if (Character.isLowerCase(c)) hasLower = true;
            else if (Character.isDigit(c)) hasDigit = true;
        }
        if (!hasUpper || !hasLower || !hasDigit) {
            throw new IllegalArgumentException("ADMIN 密码必须同时包含大写字母、小写字母和数字");
        }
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

    private <T> T withDbClient(Tenant tenant, Function<Database, T> action) {
        TenantProxyBinder.applyForTenant(tenant);
        Database client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = dbClientFactory.apply(provider);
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
