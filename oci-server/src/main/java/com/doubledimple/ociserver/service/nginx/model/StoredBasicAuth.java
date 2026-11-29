package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * proxy_config.basic_auth 列的存储结构：只保存 {SSHA} 哈希，不保存明文
 */
@Data
public class StoredBasicAuth {
    private boolean enabled;
    private String realm;
    private List<User> users = new ArrayList<User>();

    @Data
    public static class User {
        private String username;
        private String hash;
    }
}
