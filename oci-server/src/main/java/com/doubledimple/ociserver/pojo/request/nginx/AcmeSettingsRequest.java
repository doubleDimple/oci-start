package com.doubledimple.ociserver.pojo.request.nginx;

import lombok.Data;

@Data
public class AcmeSettingsRequest {
    private String email;
    private Boolean staging;
}
