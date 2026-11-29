package com.doubledimple.ociserver.service.nginx;

import lombok.Getter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * nginx -t / reload 失败。携带原始输出与解析出的错误行，控制器映射为
 * success=false, message="Nginx 配置校验失败", data={nginxOutput, errorLine}
 */
@Getter
public class NginxApplyException extends RuntimeException {

    private final String nginxOutput;
    private final NginxErrorParser.ErrorLine errorLine;

    public NginxApplyException(String message, String nginxOutput) {
        super(message);
        this.nginxOutput = nginxOutput == null ? "" : nginxOutput;
        this.errorLine = NginxErrorParser.parse(this.nginxOutput);
    }

    public Map<String, Object> toData() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("nginxOutput", nginxOutput);
        data.put("errorLine", errorLine == null ? null : errorLine.toMap());
        return data;
    }

    /** 人类可读的单行错误（任务步骤 detail 用） */
    public String summary() {
        if (errorLine != null) {
            return errorLine.getMessage() + (errorLine.getFile() != null
                    ? " (" + errorLine.getFile() + (errorLine.getLine() != null ? ":" + errorLine.getLine() : "") + ")"
                    : "");
        }
        return getMessage();
    }
}
