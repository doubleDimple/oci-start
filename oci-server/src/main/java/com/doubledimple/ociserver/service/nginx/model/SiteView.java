package com.doubledimple.ociserver.service.nginx.model;

import com.doubledimple.ociserver.pojo.request.nginx.SiteInput;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
public class SiteView extends SiteInput {
    private String status;
    private boolean cfManaged;
    private Boolean cfProxied;
    private String cfZoneId;
    private CertificateBrief certificate;
    private String createTime;
    private String updateTime;
}
