package com.doubledimple.ociserver.pojo.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateOciUserApiKeyResp {

    private String keyId;
    private String fingerprint;
    private String lifecycleState;
    private Date timeCreated;
    /** 是否由服务端自动生成密钥对（true 时返回一次性 privateKeyPem，服务端不落盘不记日志） */
    private boolean generated;
    private String privateKeyPem;
    private String publicKeyPem;
    private String ociConfigSnippet;
    private String suggestedFileName;
}
