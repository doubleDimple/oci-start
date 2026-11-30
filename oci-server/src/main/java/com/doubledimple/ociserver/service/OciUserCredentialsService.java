package com.doubledimple.ociserver.service;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ocicommon.param.ApiResponse;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.AuthToken;
import com.oracle.bmc.identity.model.Compartment;
import com.oracle.bmc.identity.model.CreateAuthTokenDetails;
import com.oracle.bmc.identity.model.CreateCustomerSecretKeyDetails;
import com.oracle.bmc.identity.model.CustomerSecretKey;
import com.oracle.bmc.identity.model.CustomerSecretKeySummary;
import com.oracle.bmc.identity.model.Policy;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.model.UpdateUserCapabilitiesDetails;
import com.oracle.bmc.identity.model.User;
import com.oracle.bmc.identity.model.UserCapabilities;
import com.oracle.bmc.identity.requests.CreateAuthTokenRequest;
import com.oracle.bmc.identity.requests.CreateCustomerSecretKeyRequest;
import com.oracle.bmc.identity.requests.DeleteAuthTokenRequest;
import com.oracle.bmc.identity.requests.DeleteCustomerSecretKeyRequest;
import com.oracle.bmc.identity.requests.GetUserRequest;
import com.oracle.bmc.identity.requests.ListAuthTokensRequest;
import com.oracle.bmc.identity.requests.ListCompartmentsRequest;
import com.oracle.bmc.identity.requests.ListCustomerSecretKeysRequest;
import com.oracle.bmc.identity.requests.ListPoliciesRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import com.oracle.bmc.identity.requests.UpdateUserCapabilitiesRequest;
import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.objectstorage.ObjectStorageClient;
import com.oracle.bmc.objectstorage.requests.GetNamespaceRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * OCI IAM 凭据全家桶与策略审计服务：
 * 1) Customer Secret Keys (S3 兼容对象存储 AK/SK)
 * 2) Auth Tokens (OCIR / Git / 授权令牌)
 * 3) User Capabilities (用户控制台/API/Token/S3/SMTP 能力开关，内置防自锁保护)
 * 4) IAM Policies 只读审计（自动标记高危提权语句）
 */
@Service
@Slf4j
public class OciUserCredentialsService {

    private static final Pattern USER_OCID_PATTERN = Pattern.compile("ocid1\\.user\\.[A-Za-z0-9._-]+");
    private static final int MAX_SECRET_KEYS_PER_USER = 2;
    private static final int MAX_AUTH_TOKENS_PER_USER = 2;
    private static final Pattern HIGH_RISK_POLICY_PATTERN = Pattern.compile(
            "\\ballow\\b.*\\bmanage\\s+(all-resources|policies|users|groups|dynamic-groups|domains|tenancy)\\b.*\\bin\\s+tenancy\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MEDIUM_RISK_POLICY_PATTERN = Pattern.compile(
            "\\ballow\\b.*\\b(manage\\s+[a-z-]+|use\\s+all-resources)\\b.*\\bin\\s+tenancy\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final TenantRepository tenantRepository;
    private final Function<Tenant, Identity> identityClientFactory;
    private final Function<Tenant, String> namespaceResolver;

    @Autowired
    public OciUserCredentialsService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                tenant -> IdentityClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(OciUtils.getProvider(tenant)),
                OciUserCredentialsService::resolveObjectStorageNamespace
        );
    }

    OciUserCredentialsService(TenantRepository tenantRepository,
                              Function<Tenant, Identity> identityClientFactory,
                              Function<Tenant, String> namespaceResolver) {
        this.tenantRepository = tenantRepository;
        this.identityClientFactory = identityClientFactory;
        this.namespaceResolver = namespaceResolver;
    }

    public ApiResponse getUserCredentialsSummary(String tenantId, String userId) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        boolean canManage = !OciPermissions.isManaged(tenant);
        boolean currentPanelUser = isSameUser(tenant.getTenantId(), normalizedUserId);

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            String homeRegion = switchToHomeRegion(identityClient, tenant);

            List<CustomerSecretKeySummary> rawSecretKeys = safeListSecretKeys(identityClient, normalizedUserId);
            List<AuthToken> rawTokens = safeListAuthTokens(identityClient, normalizedUserId);
            User user = null;
            try {
                user = identityClient.getUser(GetUserRequest.builder().userId(normalizedUserId).build()).getUser();
            } catch (Exception e) {
                log.debug("getUser capabilities fallback tenantId={}: {}", tenant.getId(), e.getMessage());
            }

            List<Map<String, Object>> secretKeyItems = new ArrayList<>();
            for (CustomerSecretKeySummary item : rawSecretKeys) {
                if (item == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", safeStr(item.getId()));
                m.put("displayName", safeStr(item.getDisplayName()));
                m.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "UNKNOWN");
                m.put("timeCreated", item.getTimeCreated());
                m.put("timeExpires", item.getTimeExpires());
                secretKeyItems.add(m);
            }
            secretKeyItems.sort(Comparator.comparing(
                    m -> (Date) m.get("timeCreated"),
                    Comparator.nullsLast(Comparator.reverseOrder())
            ));

            List<Map<String, Object>> authTokenItems = new ArrayList<>();
            for (AuthToken item : rawTokens) {
                if (item == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", safeStr(item.getId()));
                m.put("description", safeStr(item.getDescription()));
                m.put("lifecycleState", item.getLifecycleState() != null ? item.getLifecycleState().getValue() : "UNKNOWN");
                m.put("timeCreated", item.getTimeCreated());
                m.put("timeExpires", item.getTimeExpires());
                authTokenItems.add(m);
            }
            authTokenItems.sort(Comparator.comparing(
                    m -> (Date) m.get("timeCreated"),
                    Comparator.nullsLast(Comparator.reverseOrder())
            ));

            Map<String, Object> capabilities = serializeCapabilities(user != null ? user.getCapabilities() : null);
            String namespace = safeResolveNamespace(tenant);
            String activeRegion = resolveRegionCode(tenant, homeRegion);

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tenantId", String.valueOf(tenant.getId()));
            data.put("userId", normalizedUserId);
            data.put("userName", user != null ? safeStr(user.getName()) : "");
            data.put("currentPanelUser", currentPanelUser);
            data.put("canManage", canManage);
            data.put("region", activeRegion);
            data.put("homeRegion", homeRegion);
            data.put("objectStorageNamespace", namespace);
            data.put("s3Endpoint", buildS3Endpoint(namespace, activeRegion));
            data.put("maxSecretKeys", MAX_SECRET_KEYS_PER_USER);
            data.put("maxAuthTokens", MAX_AUTH_TOKENS_PER_USER);
            data.put("secretKeys", secretKeyItems);
            data.put("authTokens", authTokenItems);
            data.put("capabilities", capabilities);
            return ApiResponse.success(data);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("查询 OCI 用户凭据失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatBmcError(e, "查询 OCI 用户凭据失败"));
        } catch (Exception e) {
            log.warn("查询 OCI 用户凭据异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("查询 OCI 用户凭据失败，请检查网络连接与 OCI 凭证状态");
        }
    }

    public ApiResponse createCustomerSecretKey(String tenantId, String userId, String displayName) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持创建 S3 Customer Secret Key");
        }
        String name = StringUtils.isNotBlank(displayName)
                ? displayName.trim()
                : "s3-key-" + System.currentTimeMillis();
        if (name.length() > 100) {
            return ApiResponse.error("密钥名称长度不能超过 100 个字符");
        }

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            String homeRegion = switchToHomeRegion(identityClient, tenant);
            List<CustomerSecretKeySummary> existing = safeListSecretKeys(identityClient, normalizedUserId);
            if (existing.size() >= MAX_SECRET_KEYS_PER_USER) {
                return ApiResponse.error("该 OCI 用户已达到 Customer Secret Key 上限（最多 2 个），请先删除旧密钥");
            }
            CustomerSecretKey created = identityClient.createCustomerSecretKey(
                    CreateCustomerSecretKeyRequest.builder()
                            .userId(normalizedUserId)
                            .createCustomerSecretKeyDetails(CreateCustomerSecretKeyDetails.builder()
                                    .displayName(name)
                                    .build())
                            .opcRetryToken(UUID.randomUUID().toString())
                            .build()
            ).getCustomerSecretKey();

            String namespace = safeResolveNamespace(tenant);
            String region = resolveRegionCode(tenant, homeRegion);
            String s3Endpoint = buildS3Endpoint(namespace, region);
            String accessKeyId = created != null ? safeStr(created.getId()) : "";
            String secretKey = created != null ? safeStr(created.getKey()) : "";

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", accessKeyId);
            result.put("accessKeyId", accessKeyId);
            result.put("secretKey", secretKey);
            result.put("displayName", created != null ? safeStr(created.getDisplayName()) : name);
            result.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "ACTIVE");
            result.put("timeCreated", created != null ? created.getTimeCreated() : null);
            result.put("region", region);
            result.put("objectStorageNamespace", namespace);
            result.put("s3Endpoint", s3Endpoint);
            result.put("rcloneConfigSnippet", buildRcloneSnippet(accessKeyId, secretKey, region, s3Endpoint));
            return ApiResponse.success(result);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("创建 Customer Secret Key 失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            if (e.getStatusCode() == 409) {
                return ApiResponse.error("该用户已达到 S3 密钥上限（最多 2 个），请先删除不需要的密钥");
            }
            return ApiResponse.error(formatBmcError(e, "创建 S3 Customer Secret Key 失败"));
        } catch (Exception e) {
            log.warn("创建 Customer Secret Key 异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("创建 S3 Customer Secret Key 失败，请稍后重试");
        }
    }

    public ApiResponse deleteCustomerSecretKey(String tenantId, String userId, String keyId) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        if (StringUtils.isBlank(keyId)) {
            return ApiResponse.error("Customer Secret Key ID 不能为空");
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持删除 S3 Customer Secret Key");
        }

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            identityClient.deleteCustomerSecretKey(DeleteCustomerSecretKeyRequest.builder()
                    .userId(normalizedUserId)
                    .customerSecretKeyId(keyId.trim())
                    .build());
            return ApiResponse.success("已删除 S3 Customer Secret Key");
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("删除 Customer Secret Key 失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatBmcError(e, "删除 S3 Customer Secret Key 失败"));
        } catch (Exception e) {
            log.warn("删除 Customer Secret Key 异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("删除 S3 Customer Secret Key 失败，请稍后重试");
        }
    }

    public ApiResponse createAuthToken(String tenantId, String userId, String description) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持创建 Auth Token");
        }
        String desc = StringUtils.isNotBlank(description)
                ? description.trim()
                : "auth-token-" + System.currentTimeMillis();
        if (desc.length() > 400) {
            return ApiResponse.error("令牌描述长度不能超过 400 个字符");
        }

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            String homeRegion = switchToHomeRegion(identityClient, tenant);
            List<AuthToken> existing = safeListAuthTokens(identityClient, normalizedUserId);
            if (existing.size() >= MAX_AUTH_TOKENS_PER_USER) {
                return ApiResponse.error("该 OCI 用户已达到 Auth Token 上限（最多 2 个），请先吊销旧令牌");
            }
            AuthToken created = identityClient.createAuthToken(CreateAuthTokenRequest.builder()
                    .userId(normalizedUserId)
                    .createAuthTokenDetails(CreateAuthTokenDetails.builder()
                            .description(desc)
                            .build())
                    .opcRetryToken(UUID.randomUUID().toString())
                    .build()).getAuthToken();

            String namespace = safeResolveNamespace(tenant);
            String region = resolveRegionCode(tenant, homeRegion);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", created != null ? safeStr(created.getId()) : "");
            result.put("description", created != null ? safeStr(created.getDescription()) : desc);
            result.put("token", created != null ? safeStr(created.getToken()) : "");
            result.put("lifecycleState", created != null && created.getLifecycleState() != null
                    ? created.getLifecycleState().getValue() : "ACTIVE");
            result.put("timeCreated", created != null ? created.getTimeCreated() : null);
            result.put("region", region);
            result.put("objectStorageNamespace", namespace);
            result.put("ocirHost", StringUtils.isNotBlank(region) ? region + ".ocir.io" : "");
            return ApiResponse.success(result);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("创建 Auth Token 失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            if (e.getStatusCode() == 409) {
                return ApiResponse.error("该用户已达到 Auth Token 上限（最多 2 个），请先吊销不需要的令牌");
            }
            return ApiResponse.error(formatBmcError(e, "创建 Auth Token 失败"));
        } catch (Exception e) {
            log.warn("创建 Auth Token 异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("创建 Auth Token 失败，请稍后重试");
        }
    }

    public ApiResponse deleteAuthToken(String tenantId, String userId, String tokenId) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        if (StringUtils.isBlank(tokenId)) {
            return ApiResponse.error("Auth Token ID 不能为空");
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持吊销 Auth Token");
        }

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            identityClient.deleteAuthToken(DeleteAuthTokenRequest.builder()
                    .userId(normalizedUserId)
                    .authTokenId(tokenId.trim())
                    .build());
            return ApiResponse.success("已吊销 Auth Token");
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("吊销 Auth Token 失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatBmcError(e, "吊销 Auth Token 失败"));
        } catch (Exception e) {
            log.warn("吊销 Auth Token 异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("吊销 Auth Token 失败，请稍后重试");
        }
    }

    public ApiResponse updateUserCapabilities(String tenantId, String userId,
                                              Boolean canUseConsolePassword,
                                              Boolean canUseApiKeys,
                                              Boolean canUseAuthTokens,
                                              Boolean canUseCustomerSecretKeys,
                                              Boolean canUseSmtpCredentials) {
        final Tenant tenant;
        final String normalizedUserId;
        try {
            tenant = resolveTenant(tenantId);
            normalizedUserId = validateUserId(userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");
        if (OciPermissions.isManaged(tenant)) {
            throw new OciPermissionDeniedException("受管最小权限租户不支持修改用户能力开关");
        }
        if (isSameUser(tenant.getTenantId(), normalizedUserId) && Boolean.FALSE.equals(canUseApiKeys)) {
            return ApiResponse.error("禁止关闭当前面板正在使用的 IAM 用户的 API Key 能力，以免导致面板失联");
        }

        UpdateUserCapabilitiesDetails.Builder builder = UpdateUserCapabilitiesDetails.builder();
        if (canUseConsolePassword != null) builder.canUseConsolePassword(canUseConsolePassword);
        if (canUseApiKeys != null) builder.canUseApiKeys(canUseApiKeys);
        if (canUseAuthTokens != null) builder.canUseAuthTokens(canUseAuthTokens);
        if (canUseCustomerSecretKeys != null) builder.canUseCustomerSecretKeys(canUseCustomerSecretKeys);
        if (canUseSmtpCredentials != null) builder.canUseSmtpCredentials(canUseSmtpCredentials);

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            User updated = identityClient.updateUserCapabilities(UpdateUserCapabilitiesRequest.builder()
                    .userId(normalizedUserId)
                    .updateUserCapabilitiesDetails(builder.build())
                    .build()).getUser();
            return ApiResponse.success(serializeCapabilities(updated != null ? updated.getCapabilities() : null));
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("更新用户能力开关失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatBmcError(e, "更新用户能力开关失败"));
        } catch (Exception e) {
            log.warn("更新用户能力开关异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("更新用户能力开关失败，请稍后重试");
        }
    }

    public ApiResponse listPoliciesAudit(String tenantId) {
        final Tenant tenant;
        try {
            tenant = resolveTenant(tenantId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        }
        OciPermissions.require(tenant, "USER_READ");

        try (Identity identityClient = identityClientFactory.apply(tenant)) {
            switchToHomeRegion(identityClient, tenant);
            String rootCompartmentId = tenant.getTenancy();
            if (StringUtils.isBlank(rootCompartmentId)) {
                return ApiResponse.error("租户 Tenancy OCID 缺失");
            }

            Map<String, String> compartmentNames = new LinkedHashMap<>();
            compartmentNames.put(rootCompartmentId, "root (tenancy)");
            try {
                List<Compartment> compartments = identityClient.listCompartments(ListCompartmentsRequest.builder()
                        .compartmentId(rootCompartmentId)
                        .compartmentIdInSubtree(true)
                        .accessLevel(ListCompartmentsRequest.AccessLevel.Accessible)
                        .build()).getItems();
                if (compartments != null) {
                    for (Compartment comp : compartments) {
                        if (comp != null && comp.getLifecycleState() == Compartment.LifecycleState.Active) {
                            compartmentNames.put(comp.getId(), safeStr(comp.getName()));
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("listCompartments fallback to root compartment tenantId={}: {}", tenant.getId(), e.getMessage());
            }

            Set<String> seenPolicyIds = new LinkedHashSet<>();
            List<Map<String, Object>> policyRows = new ArrayList<>();
            int totalStatements = 0;
            int highRiskCount = 0;
            int mediumRiskCount = 0;

            for (Map.Entry<String, String> entry : compartmentNames.entrySet()) {
                List<Policy> policies = safeListPolicies(identityClient, entry.getKey());
                for (Policy policy : policies) {
                    if (policy == null || !seenPolicyIds.add(policy.getId())) {
                        continue;
                    }
                    List<String> rawStatements = policy.getStatements() != null
                            ? policy.getStatements()
                            : Collections.emptyList();
                    List<Map<String, Object>> auditedStatements = new ArrayList<>(rawStatements.size());
                    String policyRisk = "LOW";
                    int policyHigh = 0;
                    for (String stmt : rawStatements) {
                        String risk = classifyStatementRisk(stmt);
                        totalStatements++;
                        if ("HIGH".equals(risk)) {
                            highRiskCount++;
                            policyHigh++;
                            policyRisk = "HIGH";
                        } else if ("MEDIUM".equals(risk)) {
                            mediumRiskCount++;
                            if (!"HIGH".equals(policyRisk)) {
                                policyRisk = "MEDIUM";
                            }
                        }
                        Map<String, Object> sm = new LinkedHashMap<>();
                        sm.put("statement", safeStr(stmt));
                        sm.put("risk", risk);
                        auditedStatements.add(sm);
                    }

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", safeStr(policy.getId()));
                    row.put("name", safeStr(policy.getName()));
                    row.put("description", safeStr(policy.getDescription()));
                    row.put("compartmentId", safeStr(policy.getCompartmentId()));
                    row.put("compartmentName", compartmentNames.getOrDefault(policy.getCompartmentId(), safeStr(policy.getCompartmentId())));
                    row.put("lifecycleState", policy.getLifecycleState() != null ? policy.getLifecycleState().getValue() : "UNKNOWN");
                    row.put("timeCreated", policy.getTimeCreated());
                    row.put("risk", policyRisk);
                    row.put("highRiskCount", policyHigh);
                    row.put("statementCount", auditedStatements.size());
                    row.put("statements", auditedStatements);
                    policyRows.add(row);
                }
            }

            policyRows.sort(Comparator
                    .comparingInt((Map<String, Object> row) -> riskRank((String) row.get("risk")))
                    .thenComparing(row -> safeStr((String) row.get("name")), String.CASE_INSENSITIVE_ORDER));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", String.valueOf(tenant.getId()));
            result.put("totalPolicies", policyRows.size());
            result.put("totalStatements", totalStatements);
            result.put("highRiskCount", highRiskCount);
            result.put("mediumRiskCount", mediumRiskCount);
            result.put("policies", policyRows);
            return ApiResponse.success(result);
        } catch (OciPermissionDeniedException e) {
            throw e;
        } catch (BmcException e) {
            log.warn("查询 IAM 策略审计失败 tenantId={} status={}", tenant.getId(), e.getStatusCode());
            return ApiResponse.error(formatBmcError(e, "查询 IAM 策略审计失败"));
        } catch (Exception e) {
            log.warn("查询 IAM 策略审计异常 tenantId={}", tenant.getId(), e);
            return ApiResponse.error("查询 IAM 策略审计失败，请检查网络连接与 OCI 凭证状态");
        }
    }

    static String classifyStatementRisk(String statement) {
        if (StringUtils.isBlank(statement)) {
            return "LOW";
        }
        String normalized = statement.trim().replaceAll("\\s+", " ");
        if (HIGH_RISK_POLICY_PATTERN.matcher(normalized).find()) {
            return "HIGH";
        }
        if (MEDIUM_RISK_POLICY_PATTERN.matcher(normalized).find()) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private static int riskRank(String risk) {
        if ("HIGH".equals(risk)) return 0;
        if ("MEDIUM".equals(risk)) return 1;
        return 2;
    }

    private List<CustomerSecretKeySummary> safeListSecretKeys(Identity client, String userId) {
        List<CustomerSecretKeySummary> items = client.listCustomerSecretKeys(
                ListCustomerSecretKeysRequest.builder().userId(userId).build()
        ).getItems();
        return items != null ? items : Collections.emptyList();
    }

    private List<AuthToken> safeListAuthTokens(Identity client, String userId) {
        List<AuthToken> items = client.listAuthTokens(
                ListAuthTokensRequest.builder().userId(userId).build()
        ).getItems();
        return items != null ? items : Collections.emptyList();
    }

    private List<Policy> safeListPolicies(Identity client, String compartmentId) {
        try {
            List<Policy> items = client.listPolicies(
                    ListPoliciesRequest.builder().compartmentId(compartmentId).build()
            ).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listPolicies failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> serializeCapabilities(UserCapabilities caps) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("canUseConsolePassword", caps != null ? Boolean.TRUE.equals(caps.getCanUseConsolePassword()) : null);
        m.put("canUseApiKeys", caps != null ? Boolean.TRUE.equals(caps.getCanUseApiKeys()) : null);
        m.put("canUseAuthTokens", caps != null ? Boolean.TRUE.equals(caps.getCanUseAuthTokens()) : null);
        m.put("canUseCustomerSecretKeys", caps != null ? Boolean.TRUE.equals(caps.getCanUseCustomerSecretKeys()) : null);
        m.put("canUseSmtpCredentials", caps != null ? Boolean.TRUE.equals(caps.getCanUseSmtpCredentials()) : null);
        return m;
    }

    private String safeResolveNamespace(Tenant tenant) {
        try {
            String ns = namespaceResolver.apply(tenant);
            return ns != null ? ns.trim() : "";
        } catch (Exception e) {
            log.debug("resolveObjectStorageNamespace failed tenantId={}: {}", tenant.getId(), e.getMessage());
            return "";
        }
    }

    private static String resolveObjectStorageNamespace(Tenant tenant) {
        try (ObjectStorageClient osClient = ObjectStorageClient.builder()
                .clientConfigurator(ProxyContext.get())
                .build(OciUtils.getProvider(tenant))) {
            return osClient.getNamespace(GetNamespaceRequest.builder().build()).getValue();
        }
    }

    private static String buildS3Endpoint(String namespace, String region) {
        if (StringUtils.isBlank(namespace) || StringUtils.isBlank(region)) {
            return "";
        }
        return "https://" + namespace + ".compat.objectstorage." + region + ".oraclecloud.com";
    }

    private static String buildRcloneSnippet(String accessKeyId, String secretKey, String region, String endpoint) {
        StringBuilder sb = new StringBuilder();
        sb.append("[oci-s3]\n");
        sb.append("type = s3\n");
        sb.append("provider = Other\n");
        sb.append("access_key_id = ").append(accessKeyId).append('\n');
        sb.append("secret_access_key = ").append(secretKey).append('\n');
        if (StringUtils.isNotBlank(region)) {
            sb.append("region = ").append(region).append('\n');
        }
        if (StringUtils.isNotBlank(endpoint)) {
            sb.append("endpoint = ").append(endpoint).append('\n');
        }
        sb.append("force_path_style = true\n");
        return sb.toString();
    }

    private Tenant resolveTenant(String tenantId) {
        if (StringUtils.isBlank(tenantId)) {
            throw new IllegalArgumentException("租户 ID 不能为空");
        }
        final Long id;
        try {
            id = Long.valueOf(tenantId.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("租户 ID 格式错误");
        }
        Tenant tenant = tenantRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("仅支持 OCI 租户管理 IAM 凭据与策略");
        }
        return tenant;
    }

    private String validateUserId(String userId) {
        if (StringUtils.isBlank(userId)) {
            throw new IllegalArgumentException("用户 OCID 不能为空");
        }
        String trimmed = userId.trim();
        if (!USER_OCID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("用户 OCID 格式无效");
        }
        return trimmed;
    }

    private String switchToHomeRegion(Identity identityClient, Tenant tenant) {
        String homeRegion = null;
        if (StringUtils.isNotBlank(tenant.getTenancy())) {
            try {
                List<RegionSubscription> subscriptions = identityClient.listRegionSubscriptions(
                        ListRegionSubscriptionsRequest.builder()
                                .tenancyId(tenant.getTenancy())
                                .build()
                ).getItems();
                if (subscriptions != null) {
                    for (RegionSubscription sub : subscriptions) {
                        if (sub != null && Boolean.TRUE.equals(sub.getIsHomeRegion())
                                && StringUtils.isNotBlank(sub.getRegionName())) {
                            homeRegion = sub.getRegionName().trim();
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("查询主区域失败，将回退至租户配置区域 tenantId={}: {}", tenant.getId(), e.getMessage());
            }
        }
        if (StringUtils.isBlank(homeRegion)) {
            homeRegion = resolveRegionCode(tenant, "");
        }
        if (StringUtils.isNotBlank(homeRegion)) {
            identityClient.setRegion(homeRegion);
        }
        return safeStr(homeRegion);
    }

    private static String resolveRegionCode(Tenant tenant, String fallback) {
        if (StringUtils.isNotBlank(tenant.getRegion())) {
            String code = RegionEnum.getRegionCode(tenant.getRegion());
            if (StringUtils.isNotBlank(code)) {
                return code.trim();
            }
            return tenant.getRegion().trim();
        }
        return safeStr(fallback);
    }

    private static boolean isSameUser(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    private static String formatBmcError(BmcException e, String fallback) {
        if (e.getStatusCode() == 401 || e.getStatusCode() == 403 || e.getStatusCode() == 404) {
            return "当前 OCI 凭证无权操作 IAM 凭据/策略，或目标资源不存在";
        }
        String msg = e.getMessage();
        return StringUtils.isNotBlank(msg) ? fallback + "：" + msg : fallback;
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }
}
