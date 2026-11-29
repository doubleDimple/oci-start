package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

/**
 * 读取时 password 恒为 null、hasPassword=true；保存时 password 为 null/空 = 保持原密码
 */
@Data
public class BasicAuthUser {
    private String username;
    private String password;
    private Boolean hasPassword;
}
