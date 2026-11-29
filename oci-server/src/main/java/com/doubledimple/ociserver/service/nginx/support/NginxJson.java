package com.doubledimple.ociserver.service.nginx.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * JSON TEXT 列的读写（容错：解析失败返回默认值，不影响读取）
 */
@Slf4j
public final class NginxJson {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private NginxJson() {
    }

    public static String write(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON 序列化失败: " + e.getMessage(), e);
        }
    }

    public static <T> T read(String json, Class<T> type) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            log.warn("JSON 列解析失败({}): {}", type.getSimpleName(), e.getMessage());
            return null;
        }
    }

    public static <T> List<T> readList(String json, TypeReference<List<T>> type) {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<T>();
        }
        try {
            List<T> list = MAPPER.readValue(json, type);
            return list == null ? new ArrayList<T>() : list;
        } catch (Exception e) {
            log.warn("JSON 列表列解析失败: {}", e.getMessage());
            return new ArrayList<T>();
        }
    }

    public static List<String> readStrings(String json) {
        return readList(json, new TypeReference<List<String>>() {
        });
    }

    public static String writeListOrNull(List<?> list) {
        return list == null || list.isEmpty() ? null : write(list);
    }
}
