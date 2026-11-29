package com.doubledimple.ociserver.service.nginx.model;

import com.doubledimple.ociserver.pojo.request.nginx.StreamInput;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
public class StreamView extends StreamInput {
    private String status;
    private String createTime;
    private String updateTime;
}
