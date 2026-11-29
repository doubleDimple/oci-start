package com.doubledimple.ociserver.service.nginx.model;

import lombok.Data;

@Data
public class ApplyResult {
    /** 已 test + reload */
    private boolean applied;
    /** 仅写文件，Nginx 未运行 / 不可管理 */
    private boolean offline;
    /** 快照版本 */
    private Integer version;
    /** nginx -t 输出 */
    private String output;
}
