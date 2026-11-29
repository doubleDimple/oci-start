package com.doubledimple.ociserver.service.nginx.support;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 从文件末尾向前分块读取最后 N 行，避免整文件读入内存
 */
public final class LogTail {

    private static final int BLOCK = 8192;
    private static final long MAX_SCAN = 8L * 1024 * 1024;

    private LogTail() {
    }

    public static List<String> tail(File file, int lines) throws IOException {
        if (file == null || !file.isFile() || lines <= 0) {
            return new ArrayList<String>();
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long pos = length;
            long scanned = 0;
            int newlines = 0;
            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            List<byte[]> blocks = new ArrayList<byte[]>();
            while (pos > 0 && newlines <= lines && scanned < MAX_SCAN) {
                int size = (int) Math.min(BLOCK, pos);
                pos -= size;
                byte[] buf = new byte[size];
                raf.seek(pos);
                raf.readFully(buf);
                for (byte b : buf) {
                    if (b == '\n') {
                        newlines++;
                    }
                }
                blocks.add(buf);
                scanned += size;
            }
            Collections.reverse(blocks);
            for (byte[] block : blocks) {
                collected.write(block, 0, block.length);
            }
            String text = new String(collected.toByteArray(), StandardCharsets.UTF_8);
            List<String> all = new ArrayList<String>(Arrays.asList(text.split("\r?\n", -1)));
            if (!all.isEmpty() && all.get(all.size() - 1).isEmpty()) {
                all.remove(all.size() - 1);
            }
            // 起始位置不是文件开头时首行可能被截断
            if (pos > 0 && !all.isEmpty()) {
                all.remove(0);
            }
            int from = Math.max(0, all.size() - lines);
            return new ArrayList<String>(all.subList(from, all.size()));
        }
    }
}
