package com.doubledimple.ociserver.service.nginx.task;

import com.doubledimple.ociserver.service.nginx.support.NginxTimes;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 内存中的异步任务（安装 / 证书申请 / 一键反代），结构对应契约 §1。所有方法线程安全。
 */
public class NginxTask {

    public static final String RUNNING = "RUNNING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    public static final String STEP_PENDING = "PENDING";
    public static final String STEP_RUNNING = "RUNNING";
    public static final String STEP_SUCCESS = "SUCCESS";
    public static final String STEP_FAILED = "FAILED";
    public static final String STEP_SKIPPED = "SKIPPED";
    public static final String STEP_WARNING = "WARNING";

    private static final int MAX_LOGS = 500;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final String id = UUID.randomUUID().toString();
    private final String type;
    private final String title;
    private final List<Step> steps = new ArrayList<Step>();
    private final Deque<String> logs = new ArrayDeque<String>();
    private final LocalDateTime createdAt = LocalDateTime.now();
    private String status = RUNNING;
    private Map<String, Object> result;
    private String error;
    private LocalDateTime finishedAt;
    private volatile Consumer<NginxTask> listener;

    public NginxTask(String type, String title, String[][] stepDefs) {
        this.type = type;
        this.title = title;
        for (String[] def : stepDefs) {
            steps.add(new Step(def[0], def[1]));
        }
    }

    public String getId() {
        return id;
    }

    public String getType() {
        return type;
    }

    public synchronized String getStatus() {
        return status;
    }

    public synchronized String getError() {
        return error;
    }

    public synchronized LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public synchronized Map<String, Object> getResult() {
        return result;
    }

    /** 变更监听（一键反代用来把证书子任务进度镜像到自己的步骤上） */
    public void setListener(Consumer<NginxTask> listener) {
        this.listener = listener;
    }

    public void start(String key) {
        start(key, null);
    }

    public void start(String key, String detail) {
        synchronized (this) {
            Step s = step(key);
            s.status = STEP_RUNNING;
            s.startedAt = LocalDateTime.now();
            if (detail != null) {
                s.detail = detail;
            }
            appendLog("▶ " + s.label + (detail != null ? "：" + detail : ""));
        }
        notifyListener();
    }

    public void detail(String key, String detail) {
        synchronized (this) {
            step(key).detail = detail;
        }
        notifyListener();
    }

    public void succeed(String key, String detail) {
        finishStep(key, STEP_SUCCESS, detail);
    }

    public void warn(String key, String detail) {
        finishStep(key, STEP_WARNING, detail);
    }

    public void fail(String key, String detail) {
        finishStep(key, STEP_FAILED, detail);
    }

    public void skip(String key, String detail) {
        finishStep(key, STEP_SKIPPED, detail);
    }

    private void finishStep(String key, String stepStatus, String detail) {
        synchronized (this) {
            Step s = step(key);
            if (s.startedAt == null) {
                s.startedAt = LocalDateTime.now();
            }
            s.status = stepStatus;
            if (detail != null) {
                s.detail = detail;
            }
            s.finishedAt = LocalDateTime.now();
            appendLog(symbol(stepStatus) + " " + s.label + (detail != null ? "：" + detail : ""));
        }
        notifyListener();
    }

    public void log(String line) {
        if (line == null) {
            return;
        }
        synchronized (this) {
            appendLog(line);
        }
        notifyListener();
    }

    public synchronized void putResult(String key, Object value) {
        if (result == null) {
            result = new LinkedHashMap<String, Object>();
        }
        result.put(key, value);
    }

    /** 当前 RUNNING 的步骤 key，没有则 null */
    public synchronized String runningStepKey() {
        for (Step s : steps) {
            if (STEP_RUNNING.equals(s.status)) {
                return s.key;
            }
        }
        return null;
    }

    public synchronized String stepStatus(String key) {
        return step(key).status;
    }

    public synchronized String stepDetail(String key) {
        return step(key).detail;
    }

    public synchronized String stepLabel(String key) {
        return step(key).label;
    }

    void finishSuccess() {
        synchronized (this) {
            if (!RUNNING.equals(status)) {
                return;
            }
            status = SUCCESS;
            finishedAt = LocalDateTime.now();
            appendLog("任务完成");
        }
        notifyListener();
    }

    void finishFailure(String message) {
        synchronized (this) {
            if (!RUNNING.equals(status)) {
                return;
            }
            for (Step s : steps) {
                if (STEP_RUNNING.equals(s.status)) {
                    s.status = STEP_FAILED;
                    if (s.detail == null || s.detail.isEmpty()) {
                        s.detail = message;
                    }
                    s.finishedAt = LocalDateTime.now();
                }
            }
            status = FAILED;
            error = message;
            finishedAt = LocalDateTime.now();
            appendLog("✗ 任务失败：" + message);
        }
        notifyListener();
    }

    public synchronized Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<String, Object>();
        view.put("id", id);
        view.put("type", type);
        view.put("status", status);
        view.put("title", title);
        List<Map<String, Object>> stepViews = new ArrayList<Map<String, Object>>();
        for (Step s : steps) {
            Map<String, Object> sv = new LinkedHashMap<String, Object>();
            sv.put("key", s.key);
            sv.put("label", s.label);
            sv.put("status", s.status);
            sv.put("detail", s.detail);
            sv.put("startedAt", NginxTimes.format(s.startedAt));
            sv.put("finishedAt", NginxTimes.format(s.finishedAt));
            stepViews.add(sv);
        }
        view.put("steps", stepViews);
        view.put("logs", new ArrayList<String>(logs));
        view.put("result", result == null ? null : new LinkedHashMap<String, Object>(result));
        view.put("error", error);
        view.put("createdAt", NginxTimes.format(createdAt));
        view.put("finishedAt", NginxTimes.format(finishedAt));
        return view;
    }

    private Step step(String key) {
        for (Step s : steps) {
            if (s.key.equals(key)) {
                return s;
            }
        }
        throw new IllegalArgumentException("未知任务步骤: " + key);
    }

    private void appendLog(String line) {
        String prefix = LOG_TIME.format(LocalDateTime.now()) + " ";
        for (String part : line.split("\\r?\\n")) {
            logs.addLast(prefix + part);
            while (logs.size() > MAX_LOGS) {
                logs.removeFirst();
            }
        }
    }

    private static String symbol(String stepStatus) {
        if (STEP_SUCCESS.equals(stepStatus)) {
            return "✓";
        }
        if (STEP_FAILED.equals(stepStatus)) {
            return "✗";
        }
        if (STEP_WARNING.equals(stepStatus)) {
            return "!";
        }
        return "-";
    }

    private void notifyListener() {
        Consumer<NginxTask> l = listener;
        if (l != null) {
            try {
                l.accept(this);
            } catch (Exception ignore) {
                // 监听器异常不能影响任务本身
            }
        }
    }

    private static class Step {
        private final String key;
        private final String label;
        private String status = STEP_PENDING;
        private String detail;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;

        Step(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }
}
