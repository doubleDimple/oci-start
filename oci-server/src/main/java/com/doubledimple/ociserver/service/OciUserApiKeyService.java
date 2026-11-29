package com.doubledimple.ociserver.service;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.pojo.request.DeleteOciUserApiKeyRequest;
import com.doubledimple.ociserver.pojo.response.OciUserApiKeyResp;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.ApiKey;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.DeleteApiKeyRequest;
import com.oracle.bmc.identity.requests.ListApiKeysRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.model.BmcException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 查询与吊销 OCI IAM 用户 API Key（通过 OCI Identity API），
 * 自动标出当前面板正在使用的密钥并禁止误删当前活跃密钥。
 */
@Service
@Slf4j
public class OciUserApiKeyService {

    private static final Pattern USER_OCID_PATTERN = Pattern.compile("ocid1\\.user\\.[A-Za-z0-9._-]+");
    private static final Pattern FINGERPRINT_PATTERN = Pattern.compile("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){15,31}$");

    private final TenantRepository tenantRepository;
    private final Function<Tenant, Identity> identityClientFactory;

    @Autowired
    public OciUserApiKeyService(TenantRepository tenantRepository) {
        this(tenantRepository, tenant -> IdentityClient.builder()
                .clientConfigurator(ProxyContext.get())
                .build(OciUtils.getProvider(tenant)));
    }

    OciUserApiKeyService(TenantRepository tenantRepository,
                         Function<Tenant, Identity> identityClientFactory) {
        this.tenantRepository = tenantRepository;
        this.identityClientFactory = identityClientFactory;
    }

    public ApiResponse listUserApiKeys(String tenantId, String userId) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        boolean canDelete = !OciPermissions.isManaged(tenant);
        boolean currentPanelUser = isSameUser(tenant.getTenantId(), normalizedUserId);
        String currentPanelFingerprint = normalizeFingerprint(tenant.getFingerprint());

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            List<ApiKey> rawKeys = identityClient.listApiKeys(
                    ListApiKeysRequest.builder().userId(normalizedUserId).build()
            ).getItems();
            if (rawKeys == null) {
                rawKeys = Collections.emptyList();
            }

            List<OciUserApiKeyResp.ApiKeyItem> items = new ArrayList<>(rawKeys.size());
            for (ApiKey apiKey : rawKeys) {
                if (apiKey == null) {
                    continue;
                }
                String fingerprint = apiKey.getFingerprint();
                String state = apiKey.getLifecycleState() == null
                        ? "UNKNOWN"
                        : apiKey.getLifecycleState().getValue();
                boolean currentInUse = currentPanelUser && isSameFingerprint(currentPanelFingerprint, fingerprint);
                boolean deletable = canDelete
                        && !currentInUse
                        && !"DELETING".equalsIgnoreCase(state)
                        && !"DELETED".equalsIgnoreCase(state);

                items.add(OciUserApiKeyResp.ApiKeyItem.builder()
                        .keyId(apiKey.getKeyId())
                        .fingerprint(fingerprint)
                        .lifecycleState(state)
                        .inactiveStatus(apiKey.getInactiveStatus())
                        .timeCreated(apiKey.getTimeCreated())
                        .currentInUse(currentInUse)
                        .deletable(deletable)
                        .build());
            }

            items.sort(Comparator
                    .comparing(OciUserApiKeyResp.ApiKeyItem::isCurrentInUse).reversed()
                    .thenComparing(
                            OciUserApiKeyResp.ApiKeyItem::getTimeCreated,
                            Comparator.nullsLast(Comparator.reverseOrder())
                    ));

            OciUserApiKeyResp resp = OciUserApiKeyResp.builder()
                    .tenantId(String.valueOf(tenant.getId()))
                    .userId(normalizedUserId)
                    .currentPanelUser(currentPanelUser)
                    .currentPanelFingerprint(currentPanelUser ? currentPanelFingerprint : null)
                    .canDelete(canDelete)
                    .totalCount(items.size())
                    .keys(items)
                    .build();
            return ApiResponse.success(resp);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("查询 OCI 用户 API 密钥失败，租户ID={}, HTTP状态={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatListError(e));
        } catch (Exception e) {
            log.warn("查询 OCI 用户 API 密钥异常，租户ID={}", tenant.getId(), e);
            return ApiResponse.error("查询 OCI API 密钥失败，请检查网络连接与 OCI 凭证状态");
        }
    }

    public ApiResponse deleteUserApiKey(DeleteOciUserApiKeyRequest request) {
        if (request == null) {
            return ApiResponse.error("请求参数不能为空");
        }
        final Tenant tenant;
        try {
            tenant = resolveTenant(request.getTenantId());
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持通过面板删除 OCI API 密钥");
        }

        final String normalizedUserId;
        final String normalizedFingerprint;
        try {
            normalizedUserId = validateUserId(request.getUserId());
            normalizedFingerprint = validateFingerprint(request.getFingerprint());
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }

        if (isSameUser(tenant.getTenantId(), normalizedUserId)
                && isSameFingerprint(tenant.getFingerprint(), normalizedFingerprint)) {
            return ApiResponse.error("不能删除当前面板正在使用的 API 密钥，否则会导致面板与 OCI 断连");
        }

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            identityClient.deleteApiKey(DeleteApiKeyRequest.builder()
                    .userId(normalizedUserId)
                    .fingerprint(normalizedFingerprint)
                    .build());

            log.warn("已删除 OCI 用户 API 密钥，租户ID={}, userId={}, fingerprint={}",
                    tenant.getId(), normalizedUserId, normalizedFingerprint);

            Map<String, Object> result = new HashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("userId", normalizedUserId);
            result.put("fingerprint", normalizedFingerprint);
            result.put("deletedAt", new Date());
            return ApiResponse.success(result);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("删除 OCI 用户 API 密钥失败，租户ID={}, HTTP状态={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatDeleteError(e));
        } catch (Exception e) {
            log.warn("删除 OCI 用户 API 密钥异常，租户ID={}", tenant.getId(), e);
            return ApiResponse.error("删除 OCI API 密钥失败，请稍后重试");
        }
    }

    private Tenant resolveTenant(String tenantId) {
        if (tenantId == null || tenantId.trim().isEmpty()) {
            throw new IllegalArgumentException("租户ID不能为空");
        }
        Long id;
        try {
            id = Long.valueOf(tenantId.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("租户ID格式无效");
        }
        return tenantRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
    }

    private static String validateUserId(String userId) {
        String trimmed = userId == null ? "" : userId.trim();
        if (!USER_OCID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("用户 ID 必须是有效的 OCI 用户 OCID");
        }
        return trimmed;
    }

    private static String validateFingerprint(String fingerprint) {
        String normalized = normalizeFingerprint(fingerprint);
        if (normalized == null || !FINGERPRINT_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("API 密钥指纹格式无效");
        }
        return normalized;
    }

    private static String normalizeFingerprint(String fingerprint) {
        if (fingerprint == null) {
            return null;
        }
        String trimmed = fingerprint.trim().toLowerCase(Locale.ROOT);
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isSameUser(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return Objects.equals(left.trim(), right.trim());
    }

    private static boolean isSameFingerprint(String left, String right) {
        String a = normalizeFingerprint(left);
        String b = normalizeFingerprint(right);
        return a != null && a.equals(b);
    }

    private void switchToHomeRegion(Identity identityClient, Tenant tenant) {
        if (tenant.getTenancy() == null || tenant.getTenancy().trim().isEmpty()) {
            return;
        }
        try {
            List<RegionSubscription> regions = identityClient.listRegionSubscriptions(
                    ListRegionSubscriptionsRequest.builder()
                            .tenancyId(tenant.getTenancy().trim())
                            .build()
            ).getItems();
            if (regions == null) {
                return;
            }
            for (RegionSubscription region : regions) {
                if (region != null
                        && Boolean.TRUE.equals(region.getIsHomeRegion())
                        && region.getRegionName() != null
                        && !region.getRegionName().trim().isEmpty()) {
                    identityClient.setRegion(region.getRegionName().trim());
                    return;
                }
            }
        } catch (Exception e) {
            log.debug("无法查询租户主区域，继续使用当前区域请求 IAM 接口: {}", e.getMessage());
        }
    }

    private static String formatListError(BmcException e) {
        int status = e.getStatusCode();
        if (status == 401 || status == 403) {
            return "无权查看该用户的 API 密钥：当前租户凭证可能缺少 IAM 读取权限（HTTP " + status + "）";
        }
        if (status == 404) {
            return "未找到目标用户或无权访问其 API 密钥（HTTP 404）";
        }
        return "查询 OCI API 密钥失败（HTTP " + status + "）";
    }

    private static String formatDeleteError(BmcException e) {
        int status = e.getStatusCode();
        if (status == 401 || status == 403) {
            return "无权删除该 API 密钥：请确认当前租户凭证具备目标用户的 IAM 密钥管理权限（HTTP " + status + "）";
        }
        if (status == 404) {
            return "该 API 密钥不存在或已被删除（HTTP 404）";
        }
        return "删除 OCI API 密钥失败（HTTP " + status + "）";
    }
}
