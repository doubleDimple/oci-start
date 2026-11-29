package com.doubledimple.ociserver.service.nginx.task;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 任务注册表：内存存储，结束 1 小时后清理；在独立的小线程池中执行
 */
@Slf4j
@Component
public class NginxTaskRegistry {

    public static final String TYPE_INSTALL = "INSTALL";
    public static final String TYPE_CERTIFICATE = "CERTIFICATE";
    public static final String TYPE_PROVISION = "PROVISION";

    private static final long RETENTION_MINUTES = 60;

    private final Map<String, NginxTask> tasks = new ConcurrentHashMap<String, NginxTask>();

    private final ExecutorService executor = new ThreadPoolExecutor(4, 4, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "nginx-task-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    public interface TaskBody {
        void run(NginxTask task) throws Exception;
    }

    public NginxTask create(String type, String title, String[][] steps) {
        evictExpired();
        NginxTask task = new NginxTask(type, title, steps);
        tasks.put(task.getId(), task);
        return task;
    }

    public NginxTask get(String id) {
        evictExpired();
        return id == null ? null : tasks.get(id);
    }

    public boolean hasRunning(String type) {
        for (NginxTask t : tasks.values()) {
            if (type.equals(t.getType()) && NginxTask.RUNNING.equals(t.getStatus())) {
                return true;
            }
        }
        return false;
    }

    public void submit(final NginxTask task, final TaskBody body) {
        executor.submit(new Runnable() {
            @Override
            public void run() {
                runInline(task, body);
            }
        });
    }

    /** 在当前线程执行并完成任务（异常 = 失败），不向外抛出 */
    public void runInline(NginxTask task, TaskBody body) {
        try {
            body.run(task);
            task.finishSuccess();
        } catch (Throwable e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("Nginx 任务失败 [{}] {}: {}", task.getType(), task.getId(), message);
            task.finishFailure(message);
        }
    }

    private void evictExpired() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(RETENTION_MINUTES);
        Iterator<Map.Entry<String, NginxTask>> it = tasks.entrySet().iterator();
        while (it.hasNext()) {
            NginxTask t = it.next().getValue();
            LocalDateTime finished = t.getFinishedAt();
            if (finished != null && finished.isBefore(threshold)) {
                it.remove();
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
