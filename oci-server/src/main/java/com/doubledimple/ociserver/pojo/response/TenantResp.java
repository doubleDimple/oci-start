package com.doubledimple.ociserver.pojo.response;

/**
 * @version 1.0.0
 * @ClassName TenantDTO
 * @Description TODO
 * @Author doubleDimple
 * @Date 2025-03-09 12:37
 */

import com.doubledimple.dao.entity.Tenant;
import lombok.Data;
import org.apache.commons.lang3.StringUtils;

@Data
public class TenantResp {
    private String id;          // 将Long转为String
    private String tenantId;
    private String userName;
    private String tenancyName;
    private String region;
    private Boolean hasChildren;
    private Boolean isHomeRegion;

    // 从Tenant实体构造DTO
    public static TenantResp fromTenant(Tenant tenant) {
        TenantResp dto = new TenantResp();
        String displayName;
        if (StringUtils.isNotBlank(tenant.getDefName())) {
            displayName = tenant.getDefName();
        } else if (StringUtils.isNotBlank(tenant.getUserName())) {
            displayName = tenant.getUserName();
        } else {
            displayName = tenant.getTenancyName() != null ? tenant.getTenancyName() : "";
        }
        // 关键点：将Long型ID转为字符串
        dto.setId(tenant.getId() != null ? tenant.getId().toString() : null);
        dto.setTenantId(tenant.getTenantId());
        dto.setUserName(displayName);
        dto.setTenancyName(StringUtils.isNotBlank(tenant.getTenancyName()) ? tenant.getTenancyName() : displayName);
        dto.setRegion(tenant.getRegion());
        dto.setHasChildren(tenant.getHasChildren());
        dto.setIsHomeRegion(tenant.getIsHomeRegion());
        return dto;
    }
}
