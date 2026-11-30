package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.objectstorage.ObjectStorage;
import com.oracle.bmc.objectstorage.ObjectStorageClient;
import com.oracle.bmc.objectstorage.model.Bucket;
import com.oracle.bmc.objectstorage.model.CreatePreauthenticatedRequestDetails;
import com.oracle.bmc.objectstorage.model.PreauthenticatedRequest;
import com.oracle.bmc.objectstorage.model.PreauthenticatedRequestSummary;
import com.oracle.bmc.objectstorage.model.UpdateBucketDetails;
import com.oracle.bmc.objectstorage.requests.CreatePreauthenticatedRequestRequest;
import com.oracle.bmc.objectstorage.requests.DeletePreauthenticatedRequestRequest;
import com.oracle.bmc.objectstorage.requests.GetBucketRequest;
import com.oracle.bmc.objectstorage.requests.ListPreauthenticatedRequestsRequest;
import com.oracle.bmc.objectstorage.requests.UpdateBucketRequest;
import com.oracle.bmc.objectstorage.responses.CreatePreauthenticatedRequestResponse;
import com.oracle.bmc.objectstorage.responses.GetBucketResponse;
import com.oracle.bmc.objectstorage.responses.ListPreauthenticatedRequestsResponse;
import com.oracle.bmc.objectstorage.responses.UpdateBucketResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Function;

/**
 * OCI 对象存储增强服务（Always Free 20 GB 优先）：
 * 1) 存储桶实时属性与容量统计（公开权限、版本控制、自动分层、近似对象数与近似容量）
 * 2) 预认证请求 (PAR, Pre-Authenticated Requests) 全生命周期管理（列表/创建单对象或整桶读写外链/吊销）
 */
@Slf4j
@Service
public class OciObjectStorageParService {

    public static final long FREE_OBJECT_STORAGE_BYTES = 20L * 1024L * 1024L * 1024L;
    private static final long DEFAULT_PAR_TTL_SECONDS = 86400L;
    private static final long MIN_PAR_TTL_SECONDS = 60L;
    private static final long MAX_PAR_TTL_SECONDS = 315360000L; // 10 years
    private static final int MAX_PAR_LIST = 200;

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, ObjectStorage> objectStorageClientFactory;

    @Autowired
    public OciObjectStorageParService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> ObjectStorageClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider)
        );
    }

    OciObjectStorageParService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, ObjectStorage> objectStorageClientFactory) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.objectStorageClientFactory = objectStorageClientFactory;
    }

    public Map<String, Object> getBucketDetails(Long tenantId, String namespace, String bucketName) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String ns = requireText(namespace, "命名空间不能为空");
        String bucket = requireText(bucketName, "存储桶名称不能为空");
        return withObjectStorage(tenant, client -> {
            GetBucketResponse response = client.getBucket(GetBucketRequest.builder()
                    .namespaceName(ns)
                    .bucketName(bucket)
                    .fields(Arrays.asList(
                            GetBucketRequest.Fields.ApproximateCount,
                            GetBucketRequest.Fields.ApproximateSize,
                            GetBucketRequest.Fields.AutoTiering
                    ))
                    .build());
            return serializeBucket(response.getBucket());
        });
    }

    public Map<String, Object> updateBucket(
            Long tenantId,
            String namespace,
            String bucketName,
            String publicAccessType,
            String versioning,
            String autoTiering) {
        Tenant tenant = requireTenant(tenantId, "VOLUME_MANAGE");
        String ns = requireText(namespace, "命名空间不能为空");
        String bucket = requireText(bucketName, "存储桶名称不能为空");

        UpdateBucketDetails.Builder details = UpdateBucketDetails.builder();
        boolean changed = false;

        if (StringUtils.isNotBlank(publicAccessType)) {
            details.publicAccessType(parsePublicAccessType(publicAccessType));
            changed = true;
        }
        if (StringUtils.isNotBlank(versioning)) {
            details.versioning(parseVersioning(versioning));
            changed = true;
        }
        if (StringUtils.isNotBlank(autoTiering)) {
            details.autoTiering(parseAutoTiering(autoTiering));
            changed = true;
        }
        if (!changed) {
            throw new IllegalArgumentException("请至少指定一项需要修改的存储桶属性");
        }

        return withObjectStorage(tenant, client -> {
            UpdateBucketResponse response = client.updateBucket(UpdateBucketRequest.builder()
                    .namespaceName(ns)
                    .bucketName(bucket)
                    .updateBucketDetails(details.build())
                    .build());
            return serializeBucket(response.getBucket());
        });
    }

    public Map<String, Object> listPreauthenticatedRequests(
            Long tenantId,
            String namespace,
            String bucketName,
            String objectNamePrefix) {
        Tenant tenant = requireTenant(tenantId, "BASIC_READ");
        String ns = requireText(namespace, "命名空间不能为空");
        String bucket = requireText(bucketName, "存储桶名称不能为空");
        String prefix = StringUtils.trimToNull(objectNamePrefix);

        return withObjectStorage(tenant, client -> {
            List<PreauthenticatedRequestSummary> rawItems = new ArrayList<>();
            String page = null;
            int guard = 0;
            while (guard++ < 5 && rawItems.size() < MAX_PAR_LIST) {
                ListPreauthenticatedRequestsRequest.Builder req = ListPreauthenticatedRequestsRequest.builder()
                        .namespaceName(ns)
                        .bucketName(bucket)
                        .limit(Math.min(100, MAX_PAR_LIST - rawItems.size()));
                if (prefix != null) {
                    req.objectNamePrefix(prefix);
                }
                if (page != null) {
                    req.page(page);
                }
                ListPreauthenticatedRequestsResponse resp = client.listPreauthenticatedRequests(req.build());
                if (resp != null && resp.getItems() != null) {
                    rawItems.addAll(resp.getItems());
                }
                page = resp != null ? resp.getOpcNextPage() : null;
                if (StringUtils.isBlank(page)) {
                    break;
                }
            }

            rawItems.sort(Comparator.comparing(
                    PreauthenticatedRequestSummary::getTimeCreated,
                    Comparator.nullsLast(Comparator.reverseOrder())
            ));

            long now = System.currentTimeMillis();
            int activeCount = 0;
            int expiredCount = 0;
            List<Map<String, Object>> items = new ArrayList<>(rawItems.size());
            for (PreauthenticatedRequestSummary summary : rawItems) {
                boolean expired = summary.getTimeExpires() != null && summary.getTimeExpires().getTime() <= now;
                if (expired) {
                    expiredCount++;
                } else {
                    activeCount++;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", summary.getId());
                row.put("name", summary.getName());
                row.put("objectName", summary.getObjectName());
                row.put("accessType", summary.getAccessType() != null ? summary.getAccessType().getValue() : null);
                row.put("bucketListingAction", summary.getBucketListingAction() != null
                        ? summary.getBucketListingAction().getValue()
                        : PreauthenticatedRequest.BucketListingAction.Deny.getValue());
                row.put("timeCreated", formatDate(summary.getTimeCreated()));
                row.put("timeExpires", formatDate(summary.getTimeExpires()));
                row.put("expired", expired);
                items.add(row);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("namespace", ns);
            result.put("bucketName", bucket);
            result.put("items", items);
            result.put("totalCount", items.size());
            result.put("activeCount", activeCount);
            result.put("expiredCount", expiredCount);
            return result;
        });
    }

    public Map<String, Object> createPreauthenticatedRequest(
            Long tenantId,
            String namespace,
            String bucketName,
            String name,
            String accessType,
            String objectName,
            String bucketListingAction,
            Long validitySeconds,
            String timeExpiresIso) {
        Tenant tenant = requireTenant(tenantId, "VOLUME_MANAGE");
        String ns = requireText(namespace, "命名空间不能为空");
        String bucket = requireText(bucketName, "存储桶名称不能为空");

        CreatePreauthenticatedRequestDetails.AccessType parsedAccess = parseAccessType(accessType);
        String trimmedObjectName = StringUtils.trimToNull(objectName);
        boolean isSingleObject = parsedAccess == CreatePreauthenticatedRequestDetails.AccessType.ObjectRead
                || parsedAccess == CreatePreauthenticatedRequestDetails.AccessType.ObjectWrite
                || parsedAccess == CreatePreauthenticatedRequestDetails.AccessType.ObjectReadWrite;
        if (isSingleObject && trimmedObjectName == null) {
            throw new IllegalArgumentException("单对象权限模式必须填写目标对象名称");
        }

        Date expiresAt = resolveExpiryDate(validitySeconds, timeExpiresIso);
        String parName = StringUtils.trimToNull(name);
        if (parName == null) {
            parName = "PAR-" + parsedAccess.getValue() + "-" + (System.currentTimeMillis() / 1000L);
        }

        CreatePreauthenticatedRequestDetails.Builder details = CreatePreauthenticatedRequestDetails.builder()
                .name(parName)
                .accessType(parsedAccess)
                .timeExpires(expiresAt);
        if (trimmedObjectName != null) {
            details.objectName(trimmedObjectName);
        }
        if (!isSingleObject) {
            PreauthenticatedRequest.BucketListingAction listing = parseBucketListingAction(bucketListingAction);
            details.bucketListingAction(listing);
        }

        return withObjectStorage(tenant, client -> {
            CreatePreauthenticatedRequestResponse response = client.createPreauthenticatedRequest(
                    CreatePreauthenticatedRequestRequest.builder()
                            .namespaceName(ns)
                            .bucketName(bucket)
                            .createPreauthenticatedRequestDetails(details.build())
                            .build()
            );
            PreauthenticatedRequest par = response.getPreauthenticatedRequest();
            String fullUrl = resolveParFullUrl(client.getEndpoint(), par);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", par.getId());
            result.put("name", par.getName());
            result.put("objectName", par.getObjectName());
            result.put("accessType", par.getAccessType() != null ? par.getAccessType().getValue() : parsedAccess.getValue());
            result.put("bucketListingAction", par.getBucketListingAction() != null
                    ? par.getBucketListingAction().getValue()
                    : PreauthenticatedRequest.BucketListingAction.Deny.getValue());
            result.put("accessUri", par.getAccessUri());
            result.put("fullPath", par.getFullPath());
            result.put("fullUrl", fullUrl);
            result.put("timeCreated", formatDate(par.getTimeCreated()));
            result.put("timeExpires", formatDate(par.getTimeExpires()));
            return result;
        });
    }

    public void deletePreauthenticatedRequest(Long tenantId, String namespace, String bucketName, String parId) {
        Tenant tenant = requireTenant(tenantId, "VOLUME_MANAGE");
        String ns = requireText(namespace, "命名空间不能为空");
        String bucket = requireText(bucketName, "存储桶名称不能为空");
        String id = requireText(parId, "PAR ID 不能为空");
        withObjectStorage(tenant, client -> {
            client.deletePreauthenticatedRequest(DeletePreauthenticatedRequestRequest.builder()
                    .namespaceName(ns)
                    .bucketName(bucket)
                    .parId(id)
                    .build());
            return null;
        });
    }

    private Map<String, Object> serializeBucket(Bucket bucket) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (bucket == null) {
            return result;
        }
        result.put("id", bucket.getId());
        result.put("name", bucket.getName());
        result.put("namespace", bucket.getNamespace());
        result.put("compartmentId", bucket.getCompartmentId());
        result.put("publicAccessType", bucket.getPublicAccessType() != null
                ? bucket.getPublicAccessType().getValue() : "NoPublicAccess");
        result.put("storageTier", bucket.getStorageTier() != null ? bucket.getStorageTier().getValue() : "Standard");
        result.put("versioning", bucket.getVersioning() != null ? bucket.getVersioning().getValue() : "Disabled");
        result.put("autoTiering", bucket.getAutoTiering() != null ? bucket.getAutoTiering().getValue() : "Disabled");
        result.put("approximateCount", bucket.getApproximateCount());
        result.put("approximateSize", bucket.getApproximateSize());
        result.put("objectEventsEnabled", Boolean.TRUE.equals(bucket.getObjectEventsEnabled()));
        result.put("isReadOnly", Boolean.TRUE.equals(bucket.getIsReadOnly()));
        result.put("timeCreated", formatDate(bucket.getTimeCreated()));
        result.put("freeLimitBytes", FREE_OBJECT_STORAGE_BYTES);
        return result;
    }

    private static String resolveParFullUrl(String endpoint, PreauthenticatedRequest par) {
        if (par == null) {
            return null;
        }
        if (StringUtils.isNotBlank(par.getFullPath())) {
            return par.getFullPath();
        }
        String accessUri = StringUtils.trimToEmpty(par.getAccessUri());
        if (accessUri.startsWith("https://") || accessUri.startsWith("http://")) {
            return accessUri;
        }
        String base = StringUtils.trimToEmpty(endpoint);
        if (base.endsWith("/") && accessUri.startsWith("/")) {
            return base.substring(0, base.length() - 1) + accessUri;
        }
        return base + accessUri;
    }

    private static CreatePreauthenticatedRequestDetails.AccessType parseAccessType(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        if (value.isEmpty()) {
            return CreatePreauthenticatedRequestDetails.AccessType.AnyObjectRead;
        }
        for (CreatePreauthenticatedRequestDetails.AccessType type : CreatePreauthenticatedRequestDetails.AccessType.values()) {
            if (type.getValue().equalsIgnoreCase(value) || type.name().equalsIgnoreCase(value)) {
                return type;
            }
        }
        throw new IllegalArgumentException("不支持的 PAR 访问权限类型: " + raw);
    }

    private static PreauthenticatedRequest.BucketListingAction parseBucketListingAction(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        if (value.isEmpty() || "Deny".equalsIgnoreCase(value)) {
            return PreauthenticatedRequest.BucketListingAction.Deny;
        }
        if ("ListObjects".equalsIgnoreCase(value)) {
            return PreauthenticatedRequest.BucketListingAction.ListObjects;
        }
        throw new IllegalArgumentException("不支持的存储桶列举策略: " + raw);
    }

    private static UpdateBucketDetails.PublicAccessType parsePublicAccessType(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        for (UpdateBucketDetails.PublicAccessType item : UpdateBucketDetails.PublicAccessType.values()) {
            if (item.getValue().equalsIgnoreCase(value) || item.name().equalsIgnoreCase(value)) {
                return item;
            }
        }
        throw new IllegalArgumentException("不支持的公共访问类型: " + raw);
    }

    private static UpdateBucketDetails.Versioning parseVersioning(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        if ("Enabled".equalsIgnoreCase(value)) {
            return UpdateBucketDetails.Versioning.Enabled;
        }
        if ("Suspended".equalsIgnoreCase(value)) {
            return UpdateBucketDetails.Versioning.Suspended;
        }
        throw new IllegalArgumentException("版本控制仅支持 Enabled 或 Suspended: " + raw);
    }

    private static Bucket.AutoTiering parseAutoTiering(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        if ("Disabled".equalsIgnoreCase(value)) {
            return Bucket.AutoTiering.Disabled;
        }
        if ("InfrequentAccess".equalsIgnoreCase(value)) {
            return Bucket.AutoTiering.InfrequentAccess;
        }
        throw new IllegalArgumentException("自动分层仅支持 Disabled 或 InfrequentAccess: " + raw);
    }

    private static Date resolveExpiryDate(Long validitySeconds, String timeExpiresIso) {
        long now = System.currentTimeMillis();
        if (StringUtils.isNotBlank(timeExpiresIso)) {
            try {
                Instant parsed = Instant.parse(timeExpiresIso.trim());
                long diffSec = (parsed.toEpochMilli() - now) / 1000L;
                if (diffSec < MIN_PAR_TTL_SECONDS) {
                    throw new IllegalArgumentException("过期时间必须晚于当前时间至少 60 秒");
                }
                if (diffSec > MAX_PAR_TTL_SECONDS) {
                    throw new IllegalArgumentException("过期时间不能超过 10 年");
                }
                return Date.from(parsed);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("过期时间格式无效，请使用 ISO-8601 时间格式");
            }
        }
        long ttl = validitySeconds != null ? validitySeconds : DEFAULT_PAR_TTL_SECONDS;
        if (ttl < MIN_PAR_TTL_SECONDS || ttl > MAX_PAR_TTL_SECONDS) {
            throw new IllegalArgumentException("有效时长需在 60 秒至 10 年之间");
        }
        return new Date(now + ttl * 1000L);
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

    private static String requireText(String value, String message) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    private <R> R withObjectStorage(Tenant tenant, Function<ObjectStorage, R> action) {
        TenantProxyBinder.applyForTenant(tenant);
        ObjectStorage client = null;
        try {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            client = objectStorageClientFactory.apply(provider);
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
            log.debug("关闭 OCI ObjectStorage 客户端异常: {}", e.getMessage());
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
