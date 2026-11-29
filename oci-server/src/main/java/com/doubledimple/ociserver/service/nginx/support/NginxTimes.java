package com.doubledimple.ociserver.service.nginx.support;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public final class NginxTimes {

    public static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private NginxTimes() {
    }

    public static String format(LocalDateTime time) {
        return time == null ? null : FORMAT.format(time);
    }
}
