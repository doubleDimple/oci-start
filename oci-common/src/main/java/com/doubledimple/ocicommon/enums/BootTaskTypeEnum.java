package com.doubledimple.ocicommon.enums;

/**
 * 抢机 / 轮询任务类型枚举：
 * - CREATE：新建实例抢机（默认，兼容历史存量任务）
 * - RESIZE：已有实例 CPU / 内存扩容轮询
 * - START：已停机实例重新启动轮询
 */
public enum BootTaskTypeEnum {

    CREATE("CREATE", "新建抢机", "INSTANCE_CREATE"),
    RESIZE("RESIZE", "扩容轮询", "INSTANCE_UPDATE"),
    START("START", "停机启动", "INSTANCE_POWER");

    private final String code;
    private final String label;
    private final String requiredPermission;

    BootTaskTypeEnum(String code, String label, String requiredPermission) {
        this.code = code;
        this.label = label;
        this.requiredPermission = requiredPermission;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    public String getRequiredPermission() {
        return requiredPermission;
    }

    public boolean isCreate() {
        return this == CREATE;
    }

    public boolean isResize() {
        return this == RESIZE;
    }

    public boolean isStart() {
        return this == START;
    }

    public static BootTaskTypeEnum from(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return CREATE;
        }
        String normalized = raw.trim().toUpperCase();
        for (BootTaskTypeEnum value : values()) {
            if (value.code.equals(normalized)) {
                return value;
            }
        }
        return CREATE;
    }
}
