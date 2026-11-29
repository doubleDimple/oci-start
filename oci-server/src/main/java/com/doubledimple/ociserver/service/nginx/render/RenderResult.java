package com.doubledimple.ociserver.service.nginx.render;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
public class RenderResult {
    /** 相对托管目录的路径 -> 文件内容 */
    private Map<String, String> files = new LinkedHashMap<String, String>();
    private List<String> warnings = new ArrayList<String>();
}
