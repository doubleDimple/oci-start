package com.doubledimple.ociserver.service.nginx.runtime;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.nio.file.Path;

/**
 * 宿主机主配置修改前的内存快照，用于 nginx -t 失败时原子回退。
 */
@Getter
@AllArgsConstructor
public class IncludeBackup {
    private final Path confFile;
    private final byte[] originalBytes;
    private final boolean modified;

    public static IncludeBackup noop() {
        return new IncludeBackup(null, null, false);
    }
}
