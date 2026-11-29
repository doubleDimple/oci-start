package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Data
public class CertificateView {
    private Long id;
    private String domain;
    private List<String> domains;
    private String type;
    private String keyType;
    private String status;
    private String issuer;
    private String issueDate;
    private String expireDate;
    private Long daysLeft;
    private boolean autoRenew;
    private String email;
    private String lastError;
    private String taskId;
    private List<Map<String, Object>> usedBy = new ArrayList<Map<String, Object>>();
    private String createTime;
    private String updateTime;
}
