package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class BasicAuth {
    private boolean enabled;
    private String realm;
    private List<BasicAuthUser> users = new ArrayList<BasicAuthUser>();
}
