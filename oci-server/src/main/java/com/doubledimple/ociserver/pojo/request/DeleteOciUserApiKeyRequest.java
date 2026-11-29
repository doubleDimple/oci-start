package com.doubledimple.ociserver.pojo.request;

import lombok.Data;

import javax.validation.constraints.NotBlank;

@Data
public class DeleteOciUserApiKeyRequest {

    @NotBlank(message = "租户ID不能为空")
    private String tenantId;

    @NotBlank(message = "用户ID不能为空")
    private String userId;

    @NotBlank(message = "API 密钥指纹不能为空")
    private String fingerprint;
}
