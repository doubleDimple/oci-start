package com.doubledimple.ociserver.pojo.request.nginx;

import lombok.Data;

@Data
public class CertificateUploadRequest {
    private String certPem;
    private String keyPem;
}
