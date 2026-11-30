package com.doubledimple.ociserver.pojo.request;

import lombok.Data;

import javax.validation.constraints.NotBlank;

@Data
public class CreateOciUserApiKeyRequest {

    @NotBlank(message = "租户ID不能为空")
    private String tenantId;

    @NotBlank(message = "用户ID不能为空")
    private String userId;

    /**
     * 可选：用户自行提供的 PEM 公钥。留空时由服务端在内存中生成 RSA-2048 密钥对并上传公钥。
     */
    private String publicKeyPem;
}
