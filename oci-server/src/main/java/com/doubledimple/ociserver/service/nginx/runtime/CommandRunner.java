package com.doubledimple.ociserver.service.nginx.runtime;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 安全的子进程执行器：严格使用参数列表（禁止拼接 shell 命令），带超时与流式输出采集。
 */
public final class CommandRunner {

    private static final int MAX_OUTPUT_CHARS = 512 * 1024;

    private CommandRunner() {
    }

    @Getter
    @AllArgsConstructor
    public static class Result {
        private final int exitCode;
        private final String output;
        private final boolean timedOut;

        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    public static Result run(int timeoutSeconds, String... command) {
        return run(Arrays.asList(command), null, timeoutSeconds, null);
    }

    public static Result run(List<String> command, int timeoutSeconds, Consumer<String> onLine) {
        return run(command, null, timeoutSeconds, onLine);
    }

    public static Result run(List<String> command, Map<String, String> env, int timeoutSeconds,
                             final Consumer<String> onLine) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        if (env != null && !env.isEmpty()) {
            pb.environment().putAll(env);
        }
        final Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return new Result(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), false);
        }

        final StringBuilder output = new StringBuilder();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (output.length() < MAX_OUTPUT_CHARS) {
                            if (output.length() > 0) {
                                output.append('\n');
                            }
                            output.append(line);
                        }
                        if (onLine != null) {
                            try {
                                onLine.accept(line);
                            } catch (Exception ignore) {
                                // ignore callback failure
                            }
                        }
                    }
                } catch (IOException ignore) {
                    // stream closed
                }
            }
        }, "nginx-cmd-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new Result(-1, output.toString() + "\n命令执行被中断", true);
        }

        if (!finished) {
            process.destroyForcibly();
            try {
                reader.join(2000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
            if (output.length() > 0) {
                output.append('\n');
            }
            output.append("命令执行超时 (").append(timeoutSeconds).append("s)");
            return new Result(-1, output.toString(), true);
        }

        try {
            reader.join(3000);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        return new Result(process.exitValue(), output.toString(), false);
    }
}
