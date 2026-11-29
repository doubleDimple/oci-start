package com.doubledimple.ociserver.pojo.request.nginx;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class CertificateIssueRequest {
    private List<String> domains = new ArrayList<String>();
    /** LETS_ENCRYPT / CF_ORIGIN */
    private String provider;
    /** EC256 / RSA2048 */
    private String keyType;
    private String email;
    private Boolean autoRenew;
}
