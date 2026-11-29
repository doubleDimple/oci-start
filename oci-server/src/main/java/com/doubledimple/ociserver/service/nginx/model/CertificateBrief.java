package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

import java.util.List;

@Data
public class CertificateBrief {
    private Long id;
    private List<String> domains;
    private String status;
    private String expireDate;
    private Long daysLeft;
    private String type;
}
