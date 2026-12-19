package com.doubledimple.ociserver.service;

import com.doubledimple.ocicommon.param.monitor.MonitorAlert;

public interface AlertService {

    void sendAlertAsync(MonitorAlert alert);
}
