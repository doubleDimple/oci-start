package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ocicommon.enums.RegionEnum;
import com.doubledimple.ociserver.config.ProxyContext;
import com.doubledimple.ociserver.config.TenantProxyBinder;
import com.doubledimple.ociserver.service.permissions.OciPermissions;
import com.doubledimple.ociserver.utils.oracle.OciUtils;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.core.Blockstorage;
import com.oracle.bmc.core.BlockstorageClient;
import com.oracle.bmc.core.Compute;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.model.AttachParavirtualizedVolumeDetails;
import com.oracle.bmc.core.model.BootVolume;
import com.oracle.bmc.core.model.BootVolumeAttachment;
import com.oracle.bmc.core.model.BootVolumeBackup;
import com.oracle.bmc.core.model.CopyBootVolumeBackupDetails;
import com.oracle.bmc.core.model.CopyVolumeBackupDetails;
import com.oracle.bmc.core.model.CreateBootVolumeBackupDetails;
import com.oracle.bmc.core.model.CreateVolumeBackupDetails;
import com.oracle.bmc.core.model.CreateVolumeDetails;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.UpdateBootVolumeDetails;
import com.oracle.bmc.core.model.UpdateVolumeDetails;
import com.oracle.bmc.core.model.Volume;
import com.oracle.bmc.core.model.VolumeAttachment;
import com.oracle.bmc.core.model.VolumeBackup;
import com.oracle.bmc.core.requests.AttachVolumeRequest;
import com.oracle.bmc.core.requests.CopyBootVolumeBackupRequest;
import com.oracle.bmc.core.requests.CopyVolumeBackupRequest;
import com.oracle.bmc.core.requests.CreateBootVolumeBackupRequest;
import com.oracle.bmc.core.requests.CreateVolumeBackupRequest;
import com.oracle.bmc.core.requests.CreateVolumeRequest;
import com.oracle.bmc.core.requests.DeleteBootVolumeBackupRequest;
import com.oracle.bmc.core.requests.DeleteBootVolumeRequest;
import com.oracle.bmc.core.requests.DeleteVolumeBackupRequest;
import com.oracle.bmc.core.requests.DeleteVolumeRequest;
import com.oracle.bmc.core.requests.DetachVolumeRequest;
import com.oracle.bmc.core.requests.ListBootVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListBootVolumeBackupsRequest;
import com.oracle.bmc.core.requests.ListBootVolumesRequest;
import com.oracle.bmc.core.requests.ListInstancesRequest;
import com.oracle.bmc.core.requests.ListVolumeAttachmentsRequest;
import com.oracle.bmc.core.requests.ListVolumeBackupsRequest;
import com.oracle.bmc.core.requests.ListVolumesRequest;
import com.oracle.bmc.core.requests.UpdateBootVolumeRequest;
import com.oracle.bmc.core.requests.UpdateVolumeRequest;
import com.oracle.bmc.identity.Identity;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.AvailabilityDomain;
import com.oracle.bmc.identity.model.RegionSubscription;
import com.oracle.bmc.identity.requests.ListAvailabilityDomainsRequest;
import com.oracle.bmc.identity.requests.ListRegionSubscriptionsRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * OCI 块存储与快照服务（Always Free 优先）：
 * 1) 独立数据盘 (Block Volumes)：创建/从备份恢复/扩容/调优 VPUs/删除/半虚拟化挂载/卸载
 * 2) 引导卷 (Boot Volumes) 与引导卷快照 (Boot Volume Backups)：创建全量或增量快照、跨区复制、扩容调优与删除
 * 3) 数据盘备份 (Volume Backups)：创建/删除/跨区复制/从备份一键新建数据盘
 */
@Slf4j
@Service
public class OciBlockStorageService {

    public static final int FREE_STORAGE_LIMIT_GB = 200;
    public static final int FREE_BACKUP_LIMIT = 5;
    private static final long MIN_VOLUME_SIZE_GB = 50L;
    private static final long MAX_VOLUME_SIZE_GB = 32768L;
    private static final long MAX_VPUS_PER_GB = 120L;

    private final TenantRepository tenantRepository;
    private final Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Blockstorage> blockstorageClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory;
    private final Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory;
    private final BiFunction<Tenant, String, List<String>> compartmentIdsResolver;

    @Autowired
    public OciBlockStorageService(TenantRepository tenantRepository) {
        this(
                tenantRepository,
                OciUtils::getProvider,
                provider -> BlockstorageClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> ComputeClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                provider -> IdentityClient.builder()
                        .clientConfigurator(ProxyContext.get())
                        .build(provider),
                OciBlockStorageService::defaultResolveCompartmentIds
        );
    }

    OciBlockStorageService(
            TenantRepository tenantRepository,
            Function<Tenant, SimpleAuthenticationDetailsProvider> providerFactory,
            Function<SimpleAuthenticationDetailsProvider, Blockstorage> blockstorageClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Compute> computeClientFactory,
            Function<SimpleAuthenticationDetailsProvider, Identity> identityClientFactory,
            BiFunction<Tenant, String, List<String>> compartmentIdsResolver) {
        this.tenantRepository = tenantRepository;
        this.providerFactory = providerFactory;
        this.blockstorageClientFactory = blockstorageClientFactory;
        this.computeClientFactory = computeClientFactory;
        this.identityClientFactory = identityClientFactory;
        this.compartmentIdsResolver = compartmentIdsResolver;
    }

    public Map<String, Object> getOverview(Long tenantId) {
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "BASIC_READ");
        final boolean canManage = OciPermissions.allows(tenant, "VOLUME_MANAGE");
        final boolean canDeleteBootVolume = OciPermissions.allows(tenant, "BOOT_VOLUME_DELETE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String rootCompartmentId = provider.getTenantId();
            List<String> compartmentIds = compartmentIdsResolver.apply(tenant, rootCompartmentId);
            String region = resolveRegionCode(tenant, provider);

            List<String> availabilityDomains = new ArrayList<>();
            List<Map<String, Object>> subscribedRegions = new ArrayList<>();
            List<Map<String, Object>> instanceItems = new ArrayList<>();
            Map<String, Instance> instanceById = new HashMap<>();
            Map<String, VolumeAttachment> activeVolumeAttachmentByVolumeId = new HashMap<>();
            Map<String, BootVolumeAttachment> activeBootAttachmentByVolumeId = new HashMap<>();

            try (Identity identityClient = identityClientFactory.apply(provider)) {
                for (AvailabilityDomain ad : safeListAvailabilityDomains(identityClient, rootCompartmentId)) {
                    if (ad != null && StringUtils.isNotBlank(ad.getName())) {
                        availabilityDomains.add(ad.getName());
                    }
                }
                for (RegionSubscription sub : safeListRegionSubscriptions(identityClient, rootCompartmentId)) {
                    if (sub == null || StringUtils.isBlank(sub.getRegionName())) {
                        continue;
                    }
                    Map<String, Object> regionItem = new LinkedHashMap<>();
                    regionItem.put("regionName", sub.getRegionName());
                    String zhName = RegionEnum.getNameByCode(sub.getRegionName());
                    regionItem.put("regionLabel", StringUtils.isNotBlank(zhName) ? zhName : sub.getRegionName());
                    regionItem.put("isHomeRegion", Boolean.TRUE.equals(sub.getIsHomeRegion()));
                    subscribedRegions.add(regionItem);
                }
            } catch (Exception e) {
                log.debug("Identity metadata query warning for tenant {}: {}", tenant.getId(), e.getMessage());
            }

            try (Compute computeClient = computeClientFactory.apply(provider)) {
                Set<String> seenInstanceIds = new LinkedHashSet<>();
                for (String compartmentId : compartmentIds) {
                    for (Instance inst : safeListInstances(computeClient, compartmentId)) {
                        if (inst == null || !seenInstanceIds.add(inst.getId())) {
                            continue;
                        }
                        String state = inst.getLifecycleState() != null ? inst.getLifecycleState().getValue() : "";
                        if ("TERMINATED".equalsIgnoreCase(state)) {
                            continue;
                        }
                        instanceById.put(inst.getId(), inst);
                        if (StringUtils.isNotBlank(inst.getAvailabilityDomain())
                                && !availabilityDomains.contains(inst.getAvailabilityDomain())) {
                            availabilityDomains.add(inst.getAvailabilityDomain());
                        }
                        Map<String, Object> instMap = new LinkedHashMap<>();
                        instMap.put("id", safeStr(inst.getId()));
                        instMap.put("displayName", safeStr(inst.getDisplayName()));
                        instMap.put("availabilityDomain", safeStr(inst.getAvailabilityDomain()));
                        instMap.put("compartmentId", safeStr(inst.getCompartmentId()));
                        instMap.put("lifecycleState", state);
                        instMap.put("shape", safeStr(inst.getShape()));
                        instanceItems.add(instMap);
                    }

                    for (VolumeAttachment att : safeListVolumeAttachments(computeClient, compartmentId)) {
                        if (att == null || StringUtils.isBlank(att.getVolumeId())) {
                            continue;
                        }
                        VolumeAttachment.LifecycleState state = att.getLifecycleState();
                        if (state == VolumeAttachment.LifecycleState.Attached
                                || state == VolumeAttachment.LifecycleState.Attaching
                                || state == VolumeAttachment.LifecycleState.Detaching) {
                            activeVolumeAttachmentByVolumeId.put(att.getVolumeId(), att);
                        }
                    }

                    for (String ad : availabilityDomains) {
                        for (BootVolumeAttachment att : safeListBootVolumeAttachments(computeClient, compartmentId, ad)) {
                            if (att == null || StringUtils.isBlank(att.getBootVolumeId())) {
                                continue;
                            }
                            BootVolumeAttachment.LifecycleState state = att.getLifecycleState();
                            if (state == BootVolumeAttachment.LifecycleState.Attached
                                    || state == BootVolumeAttachment.LifecycleState.Attaching
                                    || state == BootVolumeAttachment.LifecycleState.Detaching) {
                                activeBootAttachmentByVolumeId.put(att.getBootVolumeId(), att);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Compute attachment query warning for tenant {}: {}", tenant.getId(), e.getMessage());
            }

            List<Map<String, Object>> blockVolumeItems = new ArrayList<>();
            List<Map<String, Object>> bootVolumeItems = new ArrayList<>();
            List<Map<String, Object>> bootBackupItems = new ArrayList<>();
            List<Map<String, Object>> volumeBackupItems = new ArrayList<>();

            Map<String, String> blockVolumeNameById = new HashMap<>();
            Map<String, String> bootVolumeNameById = new HashMap<>();

            long blockVolumeTotalGb = 0L;
            int attachedBlockVolumeCount = 0;
            long bootVolumeTotalGb = 0L;
            int unattachedBootVolumeCount = 0;
            long totalBackupUniqueGb = 0L;

            try (Blockstorage blockClient = blockstorageClientFactory.apply(provider)) {
                Set<String> seenVolIds = new LinkedHashSet<>();
                Set<String> seenBootVolIds = new LinkedHashSet<>();
                Set<String> seenBootBackupIds = new LinkedHashSet<>();
                Set<String> seenVolBackupIds = new LinkedHashSet<>();

                for (String compartmentId : compartmentIds) {
                    for (Volume vol : safeListVolumes(blockClient, compartmentId)) {
                        if (vol == null || !seenVolIds.add(vol.getId())) {
                            continue;
                        }
                        String state = vol.getLifecycleState() != null ? vol.getLifecycleState().getValue() : "";
                        if ("TERMINATED".equalsIgnoreCase(state)) {
                            continue;
                        }
                        blockVolumeNameById.put(vol.getId(), safeStr(vol.getDisplayName()));
                        if (StringUtils.isNotBlank(vol.getAvailabilityDomain())
                                && !availabilityDomains.contains(vol.getAvailabilityDomain())) {
                            availabilityDomains.add(vol.getAvailabilityDomain());
                        }
                        long sizeGb = vol.getSizeInGBs() != null ? vol.getSizeInGBs() : 0L;
                        blockVolumeTotalGb += sizeGb;

                        VolumeAttachment att = activeVolumeAttachmentByVolumeId.get(vol.getId());
                        if (att != null) {
                            attachedBlockVolumeCount++;
                        }
                        blockVolumeItems.add(serializeBlockVolume(vol, att, instanceById));
                    }

                    List<BootVolume> compartmentBootVolumes = collectBootVolumes(blockClient, compartmentId, availabilityDomains);
                    for (BootVolume bv : compartmentBootVolumes) {
                        if (bv == null || !seenBootVolIds.add(bv.getId())) {
                            continue;
                        }
                        String state = bv.getLifecycleState() != null ? bv.getLifecycleState().getValue() : "";
                        if ("TERMINATED".equalsIgnoreCase(state)) {
                            continue;
                        }
                        bootVolumeNameById.put(bv.getId(), safeStr(bv.getDisplayName()));
                        long sizeGb = bv.getSizeInGBs() != null ? bv.getSizeInGBs() : 0L;
                        bootVolumeTotalGb += sizeGb;

                        BootVolumeAttachment att = activeBootAttachmentByVolumeId.get(bv.getId());
                        if (att == null) {
                            unattachedBootVolumeCount++;
                        }
                        bootVolumeItems.add(serializeBootVolume(bv, att, instanceById));
                    }

                    for (BootVolumeBackup backup : safeListBootVolumeBackups(blockClient, compartmentId)) {
                        if (backup == null || !seenBootBackupIds.add(backup.getId())) {
                            continue;
                        }
                        String state = backup.getLifecycleState() != null ? backup.getLifecycleState().getValue() : "";
                        if ("TERMINATED".equalsIgnoreCase(state)) {
                            continue;
                        }
                        if (backup.getUniqueSizeInGBs() != null) {
                            totalBackupUniqueGb += backup.getUniqueSizeInGBs();
                        }
                        bootBackupItems.add(serializeBootVolumeBackup(backup, bootVolumeNameById));
                    }

                    for (VolumeBackup backup : safeListVolumeBackups(blockClient, compartmentId)) {
                        if (backup == null || !seenVolBackupIds.add(backup.getId())) {
                            continue;
                        }
                        String state = backup.getLifecycleState() != null ? backup.getLifecycleState().getValue() : "";
                        if ("TERMINATED".equalsIgnoreCase(state)) {
                            continue;
                        }
                        if (backup.getUniqueSizeInGBs() != null) {
                            totalBackupUniqueGb += backup.getUniqueSizeInGBs();
                        }
                        volumeBackupItems.add(serializeVolumeBackup(backup, blockVolumeNameById));
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException("查询块存储与快照失败: " + e.getMessage(), e);
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("blockVolumeCount", blockVolumeItems.size());
            summary.put("attachedBlockVolumeCount", attachedBlockVolumeCount);
            summary.put("blockVolumeTotalGb", blockVolumeTotalGb);
            summary.put("bootVolumeCount", bootVolumeItems.size());
            summary.put("unattachedBootVolumeCount", unattachedBootVolumeCount);
            summary.put("bootVolumeTotalGb", bootVolumeTotalGb);
            summary.put("totalStorageGb", blockVolumeTotalGb + bootVolumeTotalGb);
            summary.put("freeStorageLimitGb", FREE_STORAGE_LIMIT_GB);
            summary.put("bootBackupCount", bootBackupItems.size());
            summary.put("volumeBackupCount", volumeBackupItems.size());
            summary.put("totalBackupCount", bootBackupItems.size() + volumeBackupItems.size());
            summary.put("freeBackupLimit", FREE_BACKUP_LIMIT);
            summary.put("totalBackupUniqueGb", totalBackupUniqueGb);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenant.getId());
            result.put("tenantName", resolveTenantDisplayName(tenant));
            result.put("region", region);
            String regionLabel = RegionEnum.getNameByCode(region);
            result.put("regionLabel", StringUtils.isNotBlank(regionLabel) ? regionLabel : region);
            result.put("rootCompartmentId", safeStr(rootCompartmentId));
            result.put("canManage", canManage);
            result.put("canDeleteBootVolume", canDeleteBootVolume);
            result.put("availabilityDomains", availabilityDomains);
            result.put("subscribedRegions", subscribedRegions);
            result.put("instances", instanceItems);
            result.put("blockVolumes", blockVolumeItems);
            result.put("bootVolumes", bootVolumeItems);
            result.put("bootVolumeBackups", bootBackupItems);
            result.put("volumeBackups", volumeBackupItems);
            result.put("summary", summary);
            return result;
        });
    }

    public Map<String, Object> createBlockVolume(
            Long tenantId,
            String compartmentIdParam,
            String availabilityDomain,
            String displayName,
            Long sizeInGBs,
            Long vpusPerGB,
            String volumeBackupId) {
        if (StringUtils.isBlank(availabilityDomain)) {
            throw new IllegalArgumentException("请选择可用性域 (Availability Domain)");
        }
        long targetSize = sizeInGBs != null ? sizeInGBs : MIN_VOLUME_SIZE_GB;
        validateVolumeSize(targetSize);
        long targetVpus = vpusPerGB != null ? vpusPerGB : 10L;
        validateVpus(targetVpus);

        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            String compartmentId = StringUtils.isNotBlank(compartmentIdParam)
                    ? compartmentIdParam.trim()
                    : provider.getTenantId();
            CreateVolumeDetails.Builder details = CreateVolumeDetails.builder()
                    .compartmentId(compartmentId)
                    .availabilityDomain(availabilityDomain.trim())
                    .displayName(StringUtils.isNotBlank(displayName)
                            ? displayName.trim()
                            : "block-vol-" + System.currentTimeMillis())
                    .sizeInGBs(targetSize)
                    .vpusPerGB(targetVpus);
            if (StringUtils.isNotBlank(volumeBackupId)) {
                details.volumeBackupId(volumeBackupId.trim());
            }

            return withBlockstorage(provider, blockClient -> {
                Volume created = blockClient.createVolume(CreateVolumeRequest.builder()
                        .createVolumeDetails(details.build())
                        .build()).getVolume();
                return serializeBlockVolume(created, null, Collections.emptyMap());
            });
        });
    }

    public Map<String, Object> updateBlockVolume(
            Long tenantId,
            String volumeId,
            String displayName,
            Long sizeInGBs,
            Long vpusPerGB) {
        if (StringUtils.isBlank(volumeId)) {
            throw new IllegalArgumentException("volumeId 不能为空");
        }
        if (sizeInGBs != null) {
            validateVolumeSize(sizeInGBs);
        }
        if (vpusPerGB != null) {
            validateVpus(vpusPerGB);
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            UpdateVolumeDetails.Builder details = UpdateVolumeDetails.builder();
            boolean changed = false;
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
                changed = true;
            }
            if (sizeInGBs != null) {
                details.sizeInGBs(sizeInGBs);
                changed = true;
            }
            if (vpusPerGB != null) {
                details.vpusPerGB(vpusPerGB);
                changed = true;
            }
            if (!changed) {
                throw new IllegalArgumentException("请至少修改名称、容量或性能 VPUs 之一");
            }
            return withBlockstorage(provider, blockClient -> {
                Volume updated = blockClient.updateVolume(UpdateVolumeRequest.builder()
                        .volumeId(volumeId.trim())
                        .updateVolumeDetails(details.build())
                        .build()).getVolume();
                return serializeBlockVolume(updated, null, Collections.emptyMap());
            });
        });
    }

    public void deleteBlockVolume(Long tenantId, String volumeId) {
        if (StringUtils.isBlank(volumeId)) {
            throw new IllegalArgumentException("volumeId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            return withBlockstorage(provider, blockClient -> {
                blockClient.deleteVolume(DeleteVolumeRequest.builder()
                        .volumeId(volumeId.trim())
                        .build());
                return null;
            });
        });
    }

    public Map<String, Object> attachBlockVolume(
            Long tenantId,
            String volumeId,
            String instanceId,
            String displayName,
            boolean isReadOnly,
            boolean isShareable) {
        if (StringUtils.isBlank(volumeId)) {
            throw new IllegalArgumentException("volumeId 不能为空");
        }
        if (StringUtils.isBlank(instanceId)) {
            throw new IllegalArgumentException("请选择目标实例");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            AttachParavirtualizedVolumeDetails.Builder details = AttachParavirtualizedVolumeDetails.builder()
                    .volumeId(volumeId.trim())
                    .instanceId(instanceId.trim())
                    .isReadOnly(isReadOnly)
                    .isShareable(isShareable);
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
            }
            return withCompute(provider, computeClient -> {
                VolumeAttachment att = computeClient.attachVolume(AttachVolumeRequest.builder()
                        .attachVolumeDetails(details.build())
                        .build()).getVolumeAttachment();
                Map<String, Object> item = new LinkedHashMap<>();
                if (att != null) {
                    item.put("id", safeStr(att.getId()));
                    item.put("volumeId", safeStr(att.getVolumeId()));
                    item.put("instanceId", safeStr(att.getInstanceId()));
                    item.put("displayName", safeStr(att.getDisplayName()));
                    item.put("device", safeStr(att.getDevice()));
                    item.put("lifecycleState", att.getLifecycleState() != null ? att.getLifecycleState().getValue() : "");
                    item.put("isReadOnly", Boolean.TRUE.equals(att.getIsReadOnly()));
                }
                return item;
            });
        });
    }

    public void detachBlockVolume(Long tenantId, String attachmentId) {
        if (StringUtils.isBlank(attachmentId)) {
            throw new IllegalArgumentException("attachmentId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            return withCompute(provider, computeClient -> {
                computeClient.detachVolume(DetachVolumeRequest.builder()
                        .volumeAttachmentId(attachmentId.trim())
                        .build());
                return null;
            });
        });
    }

    public Map<String, Object> createVolumeBackup(
            Long tenantId,
            String volumeId,
            String displayName,
            String type) {
        if (StringUtils.isBlank(volumeId)) {
            throw new IllegalArgumentException("volumeId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        CreateVolumeBackupDetails.Type backupType = "FULL".equalsIgnoreCase(StringUtils.trimToEmpty(type))
                ? CreateVolumeBackupDetails.Type.Full
                : CreateVolumeBackupDetails.Type.Incremental;

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            CreateVolumeBackupDetails details = CreateVolumeBackupDetails.builder()
                    .volumeId(volumeId.trim())
                    .displayName(StringUtils.isNotBlank(displayName)
                            ? displayName.trim()
                            : "vol-backup-" + System.currentTimeMillis())
                    .type(backupType)
                    .build();
            return withBlockstorage(provider, blockClient -> {
                VolumeBackup created = blockClient.createVolumeBackup(CreateVolumeBackupRequest.builder()
                        .createVolumeBackupDetails(details)
                        .build()).getVolumeBackup();
                return serializeVolumeBackup(created, Collections.emptyMap());
            });
        });
    }

    public void deleteVolumeBackup(Long tenantId, String backupId) {
        if (StringUtils.isBlank(backupId)) {
            throw new IllegalArgumentException("backupId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            return withBlockstorage(provider, blockClient -> {
                blockClient.deleteVolumeBackup(DeleteVolumeBackupRequest.builder()
                        .volumeBackupId(backupId.trim())
                        .build());
                return null;
            });
        });
    }

    public Map<String, Object> copyVolumeBackup(
            Long tenantId,
            String backupId,
            String destinationRegion,
            String displayName) {
        if (StringUtils.isBlank(backupId)) {
            throw new IllegalArgumentException("backupId 不能为空");
        }
        if (StringUtils.isBlank(destinationRegion)) {
            throw new IllegalArgumentException("请选择目标区域");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            CopyVolumeBackupDetails.Builder details = CopyVolumeBackupDetails.builder()
                    .destinationRegion(destinationRegion.trim());
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
            }
            return withBlockstorage(provider, blockClient -> {
                VolumeBackup copied = blockClient.copyVolumeBackup(CopyVolumeBackupRequest.builder()
                        .volumeBackupId(backupId.trim())
                        .copyVolumeBackupDetails(details.build())
                        .build()).getVolumeBackup();
                return serializeVolumeBackup(copied, Collections.emptyMap());
            });
        });
    }

    public Map<String, Object> updateBootVolume(
            Long tenantId,
            String bootVolumeId,
            String displayName,
            Long sizeInGBs,
            Long vpusPerGB) {
        if (StringUtils.isBlank(bootVolumeId)) {
            throw new IllegalArgumentException("bootVolumeId 不能为空");
        }
        if (sizeInGBs != null) {
            validateVolumeSize(sizeInGBs);
        }
        if (vpusPerGB != null) {
            validateVpus(vpusPerGB);
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            UpdateBootVolumeDetails.Builder details = UpdateBootVolumeDetails.builder();
            boolean changed = false;
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
                changed = true;
            }
            if (sizeInGBs != null) {
                details.sizeInGBs(sizeInGBs);
                changed = true;
            }
            if (vpusPerGB != null) {
                details.vpusPerGB(vpusPerGB);
                changed = true;
            }
            if (!changed) {
                throw new IllegalArgumentException("请至少修改名称、容量或性能 VPUs 之一");
            }
            return withBlockstorage(provider, blockClient -> {
                BootVolume updated = blockClient.updateBootVolume(UpdateBootVolumeRequest.builder()
                        .bootVolumeId(bootVolumeId.trim())
                        .updateBootVolumeDetails(details.build())
                        .build()).getBootVolume();
                return serializeBootVolume(updated, null, Collections.emptyMap());
            });
        });
    }

    public void deleteBootVolume(Long tenantId, String bootVolumeId) {
        if (StringUtils.isBlank(bootVolumeId)) {
            throw new IllegalArgumentException("bootVolumeId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "BOOT_VOLUME_DELETE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            return withBlockstorage(provider, blockClient -> {
                blockClient.deleteBootVolume(DeleteBootVolumeRequest.builder()
                        .bootVolumeId(bootVolumeId.trim())
                        .build());
                return null;
            });
        });
    }

    public Map<String, Object> createBootVolumeBackup(
            Long tenantId,
            String bootVolumeId,
            String displayName,
            String type) {
        if (StringUtils.isBlank(bootVolumeId)) {
            throw new IllegalArgumentException("bootVolumeId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        CreateBootVolumeBackupDetails.Type backupType = "FULL".equalsIgnoreCase(StringUtils.trimToEmpty(type))
                ? CreateBootVolumeBackupDetails.Type.Full
                : CreateBootVolumeBackupDetails.Type.Incremental;

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            CreateBootVolumeBackupDetails details = CreateBootVolumeBackupDetails.builder()
                    .bootVolumeId(bootVolumeId.trim())
                    .displayName(StringUtils.isNotBlank(displayName)
                            ? displayName.trim()
                            : "boot-snap-" + System.currentTimeMillis())
                    .type(backupType)
                    .build();
            return withBlockstorage(provider, blockClient -> {
                BootVolumeBackup created = blockClient.createBootVolumeBackup(CreateBootVolumeBackupRequest.builder()
                        .createBootVolumeBackupDetails(details)
                        .build()).getBootVolumeBackup();
                return serializeBootVolumeBackup(created, Collections.emptyMap());
            });
        });
    }

    public void deleteBootVolumeBackup(Long tenantId, String backupId) {
        if (StringUtils.isBlank(backupId)) {
            throw new IllegalArgumentException("backupId 不能为空");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");
        TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            return withBlockstorage(provider, blockClient -> {
                blockClient.deleteBootVolumeBackup(DeleteBootVolumeBackupRequest.builder()
                        .bootVolumeBackupId(backupId.trim())
                        .build());
                return null;
            });
        });
    }

    public Map<String, Object> copyBootVolumeBackup(
            Long tenantId,
            String backupId,
            String destinationRegion,
            String displayName) {
        if (StringUtils.isBlank(backupId)) {
            throw new IllegalArgumentException("backupId 不能为空");
        }
        if (StringUtils.isBlank(destinationRegion)) {
            throw new IllegalArgumentException("请选择目标区域");
        }
        final Tenant tenant = loadOciTenant(tenantId);
        OciPermissions.require(tenant, "VOLUME_MANAGE");

        return TenantProxyBinder.callWithTenant(tenant, () -> {
            SimpleAuthenticationDetailsProvider provider = providerFactory.apply(tenant);
            CopyBootVolumeBackupDetails.Builder details = CopyBootVolumeBackupDetails.builder()
                    .destinationRegion(destinationRegion.trim());
            if (StringUtils.isNotBlank(displayName)) {
                details.displayName(displayName.trim());
            }
            return withBlockstorage(provider, blockClient -> {
                BootVolumeBackup copied = blockClient.copyBootVolumeBackup(CopyBootVolumeBackupRequest.builder()
                        .bootVolumeBackupId(backupId.trim())
                        .copyBootVolumeBackupDetails(details.build())
                        .build()).getBootVolumeBackup();
                return serializeBootVolumeBackup(copied, Collections.emptyMap());
            });
        });
    }

    private <T> T withBlockstorage(SimpleAuthenticationDetailsProvider provider, Function<Blockstorage, T> action) {
        try (Blockstorage client = blockstorageClientFactory.apply(provider)) {
            return action.apply(client);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    private <T> T withCompute(SimpleAuthenticationDetailsProvider provider, Function<Compute, T> action) {
        try (Compute client = computeClientFactory.apply(provider)) {
            return action.apply(client);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    private List<BootVolume> collectBootVolumes(
            Blockstorage client,
            String compartmentId,
            List<String> availabilityDomains) {
        if (availabilityDomains == null || availabilityDomains.isEmpty()) {
            return safeListBootVolumes(client, compartmentId, null);
        }
        List<BootVolume> all = new ArrayList<>();
        for (String ad : availabilityDomains) {
            all.addAll(safeListBootVolumes(client, compartmentId, ad));
        }
        return all;
    }

    private List<AvailabilityDomain> safeListAvailabilityDomains(Identity client, String compartmentId) {
        try {
            List<AvailabilityDomain> items = client.listAvailabilityDomains(
                    ListAvailabilityDomainsRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listAvailabilityDomains failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<RegionSubscription> safeListRegionSubscriptions(Identity client, String tenancyId) {
        try {
            List<RegionSubscription> items = client.listRegionSubscriptions(
                    ListRegionSubscriptionsRequest.builder().tenancyId(tenancyId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listRegionSubscriptions failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<Instance> safeListInstances(Compute client, String compartmentId) {
        try {
            List<Instance> items = client.listInstances(
                    ListInstancesRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listInstances failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<VolumeAttachment> safeListVolumeAttachments(Compute client, String compartmentId) {
        try {
            List<VolumeAttachment> items = client.listVolumeAttachments(
                    ListVolumeAttachmentsRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listVolumeAttachments failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<BootVolumeAttachment> safeListBootVolumeAttachments(
            Compute client,
            String compartmentId,
            String availabilityDomain) {
        try {
            List<BootVolumeAttachment> items = client.listBootVolumeAttachments(
                    ListBootVolumeAttachmentsRequest.builder()
                            .compartmentId(compartmentId)
                            .availabilityDomain(availabilityDomain)
                            .build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listBootVolumeAttachments failed ad={}: {}", availabilityDomain, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<Volume> safeListVolumes(Blockstorage client, String compartmentId) {
        try {
            List<Volume> items = client.listVolumes(
                    ListVolumesRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listVolumes failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<BootVolume> safeListBootVolumes(Blockstorage client, String compartmentId, String availabilityDomain) {
        try {
            ListBootVolumesRequest.Builder req = ListBootVolumesRequest.builder().compartmentId(compartmentId);
            if (StringUtils.isNotBlank(availabilityDomain)) {
                req.availabilityDomain(availabilityDomain);
            }
            List<BootVolume> items = client.listBootVolumes(req.build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listBootVolumes failed compartment={} ad={}: {}", compartmentId, availabilityDomain, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<BootVolumeBackup> safeListBootVolumeBackups(Blockstorage client, String compartmentId) {
        try {
            List<BootVolumeBackup> items = client.listBootVolumeBackups(
                    ListBootVolumeBackupsRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listBootVolumeBackups failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<VolumeBackup> safeListVolumeBackups(Blockstorage client, String compartmentId) {
        try {
            List<VolumeBackup> items = client.listVolumeBackups(
                    ListVolumeBackupsRequest.builder().compartmentId(compartmentId).build()).getItems();
            return items != null ? items : Collections.emptyList();
        } catch (Exception e) {
            log.debug("listVolumeBackups failed compartment={}: {}", compartmentId, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> serializeBlockVolume(
            Volume vol,
            VolumeAttachment attachment,
            Map<String, Instance> instanceById) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (vol == null) {
            return m;
        }
        m.put("id", safeStr(vol.getId()));
        m.put("displayName", safeStr(vol.getDisplayName()));
        m.put("compartmentId", safeStr(vol.getCompartmentId()));
        m.put("availabilityDomain", safeStr(vol.getAvailabilityDomain()));
        m.put("sizeInGBs", vol.getSizeInGBs() != null ? vol.getSizeInGBs() : 0L);
        m.put("vpusPerGB", vol.getVpusPerGB() != null ? vol.getVpusPerGB() : 10L);
        m.put("vpusLabel", formatVpusLabel(vol.getVpusPerGB()));
        m.put("lifecycleState", vol.getLifecycleState() != null ? vol.getLifecycleState().getValue() : "");
        m.put("isAutoTuneEnabled", Boolean.TRUE.equals(vol.getIsAutoTuneEnabled()));
        m.put("timeCreated", formatDate(vol.getTimeCreated()));
        m.put("attached", attachment != null);
        if (attachment != null) {
            m.put("attachmentId", safeStr(attachment.getId()));
            m.put("attachedInstanceId", safeStr(attachment.getInstanceId()));
            Instance inst = instanceById != null ? instanceById.get(attachment.getInstanceId()) : null;
            m.put("attachedInstanceName", inst != null ? safeStr(inst.getDisplayName()) : safeStr(attachment.getInstanceId()));
            m.put("attachmentState", attachment.getLifecycleState() != null ? attachment.getLifecycleState().getValue() : "");
            m.put("device", safeStr(attachment.getDevice()));
            m.put("isReadOnly", Boolean.TRUE.equals(attachment.getIsReadOnly()));
        } else {
            m.put("attachmentId", "");
            m.put("attachedInstanceId", "");
            m.put("attachedInstanceName", "");
            m.put("attachmentState", "");
            m.put("device", "");
            m.put("isReadOnly", false);
        }
        return m;
    }

    private Map<String, Object> serializeBootVolume(
            BootVolume bv,
            BootVolumeAttachment attachment,
            Map<String, Instance> instanceById) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (bv == null) {
            return m;
        }
        m.put("id", safeStr(bv.getId()));
        m.put("displayName", safeStr(bv.getDisplayName()));
        m.put("compartmentId", safeStr(bv.getCompartmentId()));
        m.put("availabilityDomain", safeStr(bv.getAvailabilityDomain()));
        m.put("sizeInGBs", bv.getSizeInGBs() != null ? bv.getSizeInGBs() : 0L);
        m.put("vpusPerGB", bv.getVpusPerGB() != null ? bv.getVpusPerGB() : 10L);
        m.put("vpusLabel", formatVpusLabel(bv.getVpusPerGB()));
        m.put("lifecycleState", bv.getLifecycleState() != null ? bv.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(bv.getTimeCreated()));
        m.put("attached", attachment != null);
        if (attachment != null) {
            m.put("attachmentId", safeStr(attachment.getId()));
            m.put("attachedInstanceId", safeStr(attachment.getInstanceId()));
            Instance inst = instanceById != null ? instanceById.get(attachment.getInstanceId()) : null;
            m.put("attachedInstanceName", inst != null ? safeStr(inst.getDisplayName()) : safeStr(attachment.getInstanceId()));
            m.put("attachmentState", attachment.getLifecycleState() != null ? attachment.getLifecycleState().getValue() : "");
        } else {
            m.put("attachmentId", "");
            m.put("attachedInstanceId", "");
            m.put("attachedInstanceName", "");
            m.put("attachmentState", "");
        }
        return m;
    }

    private Map<String, Object> serializeBootVolumeBackup(
            BootVolumeBackup b,
            Map<String, String> bootVolumeNameById) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (b == null) {
            return m;
        }
        m.put("id", safeStr(b.getId()));
        m.put("displayName", safeStr(b.getDisplayName()));
        m.put("bootVolumeId", safeStr(b.getBootVolumeId()));
        String sourceName = bootVolumeNameById != null ? bootVolumeNameById.get(b.getBootVolumeId()) : null;
        m.put("bootVolumeName", StringUtils.isNotBlank(sourceName) ? sourceName : "");
        m.put("compartmentId", safeStr(b.getCompartmentId()));
        m.put("sizeInGBs", b.getSizeInGBs() != null ? b.getSizeInGBs() : 0L);
        m.put("uniqueSizeInGBs", b.getUniqueSizeInGBs() != null ? b.getUniqueSizeInGBs() : 0L);
        m.put("type", b.getType() != null ? b.getType().getValue() : "");
        m.put("sourceType", b.getSourceType() != null ? b.getSourceType().getValue() : "");
        m.put("lifecycleState", b.getLifecycleState() != null ? b.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(b.getTimeCreated()));
        return m;
    }

    private Map<String, Object> serializeVolumeBackup(
            VolumeBackup b,
            Map<String, String> volumeNameById) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (b == null) {
            return m;
        }
        m.put("id", safeStr(b.getId()));
        m.put("displayName", safeStr(b.getDisplayName()));
        m.put("volumeId", safeStr(b.getVolumeId()));
        String sourceName = volumeNameById != null ? volumeNameById.get(b.getVolumeId()) : null;
        m.put("volumeName", StringUtils.isNotBlank(sourceName) ? sourceName : "");
        m.put("compartmentId", safeStr(b.getCompartmentId()));
        m.put("sizeInGBs", b.getSizeInGBs() != null ? b.getSizeInGBs() : 0L);
        m.put("uniqueSizeInGBs", b.getUniqueSizeInGBs() != null ? b.getUniqueSizeInGBs() : 0L);
        m.put("type", b.getType() != null ? b.getType().getValue() : "");
        m.put("sourceType", b.getSourceType() != null ? b.getSourceType().getValue() : "");
        m.put("lifecycleState", b.getLifecycleState() != null ? b.getLifecycleState().getValue() : "");
        m.put("timeCreated", formatDate(b.getTimeCreated()));
        return m;
    }

    private Tenant loadOciTenant(Long tenantId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("tenantId 不能为空");
        }
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("未找到对应租户记录"));
        if (tenant.getCloudType() != 1) {
            throw new IllegalArgumentException("块存储与快照仅支持 OCI 租户");
        }
        return tenant;
    }

    private static List<String> defaultResolveCompartmentIds(Tenant tenant, String rootCompartmentId) {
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

    private static String resolveRegionCode(Tenant tenant, SimpleAuthenticationDetailsProvider provider) {
        if (provider != null && provider.getRegion() != null && StringUtils.isNotBlank(provider.getRegion().getRegionId())) {
            return provider.getRegion().getRegionId();
        }
        if (StringUtils.isNotBlank(tenant.getRegion())) {
            String code = RegionEnum.getRegionCode(tenant.getRegion());
            return StringUtils.isNotBlank(code) ? code : tenant.getRegion();
        }
        return "";
    }

    private static String resolveTenantDisplayName(Tenant tenant) {
        if (StringUtils.isNotBlank(tenant.getDefName())) {
            return tenant.getDefName().trim();
        }
        if (StringUtils.isNotBlank(tenant.getUserName())) {
            return tenant.getUserName().trim();
        }
        return safeStr(tenant.getTenancyName());
    }

    private static void validateVolumeSize(long sizeGb) {
        if (sizeGb < MIN_VOLUME_SIZE_GB || sizeGb > MAX_VOLUME_SIZE_GB) {
            throw new IllegalArgumentException("容量必须在 " + MIN_VOLUME_SIZE_GB + " GB 至 " + MAX_VOLUME_SIZE_GB + " GB 之间");
        }
    }

    private static void validateVpus(long vpus) {
        if (vpus < 0 || vpus > MAX_VPUS_PER_GB || (vpus % 10L != 0L)) {
            throw new IllegalArgumentException("性能等级 (VPUs/GB) 必须为 0 至 120 之间且为 10 的倍数");
        }
    }

    private static String formatVpusLabel(Long vpus) {
        if (vpus == null || vpus == 10L) {
            return "10 VPUs (均衡)";
        }
        if (vpus == 0L) {
            return "0 VPUs (低成本)";
        }
        if (vpus == 20L) {
            return "20 VPUs (高性能)";
        }
        return vpus + " VPUs (超高)";
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String formatDate(Date date) {
        if (date == null) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date) + " UTC";
    }
}
