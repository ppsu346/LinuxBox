package com.linuxbox.app;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 多镜像下载器：支持断点续传、失败自动切换镜像、进度回调。
 */
public final class HttpDownloader {

    public interface Listener {
        void onLog(String line);

        void onProgress(long downloaded, long total);
    }

    private HttpDownloader() {
    }

    public static class MirrorFail extends IOException {
        public final String mirror;

        MirrorFail(String mirror, String msg) {
            super(msg);
            this.mirror = mirror;
        }
    }

    /**
     * 依次尝试 mirrors 中的地址，成功返回落盘文件。
     */
    public static File download(File target, String[][] mirrors, Listener l) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建下载目录：" + parent);
        }
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < mirrors.length; i++) {
            String name = mirrors[i][0];
            String url = mirrors[i][1];
            l.onLog("→ 镜像 " + (i + 1) + "/" + mirrors.length + "：" + name);
            try {
                downloadOne(target, url, name, l);
                l.onLog("✓ 下载完成（来源：" + name + "）");
                return target;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                l.onLog("✗ " + name + " 失败：" + msg);
                errors.add(name + ": " + msg);
            }
        }
        throw new IOException("所有镜像均失败：\n" + String.join("\n", errors));
    }

    private static void downloadOne(File target, String urlStr, String name, Listener l) throws IOException {
        long existing = target.exists() ? target.length() : 0L;
        IOException lastErr = null;

        // 最多两次：第一次带 Range 续传，若服务器不支持则从头开始
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            RandomAccessFile raf = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "LinuxBox/" + Config.APP_VERSION);
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (existing > 0) {
                    conn.setRequestProperty("Range", "bytes=" + existing + "-");
                }

                int code = conn.getResponseCode();
                if (code == 416) {
                    // 已下载完整
                    return;
                }
                if (code != HttpURLConnection.HTTP_OK && code != 206) {
                    throw new IOException("HTTP " + code);
                }

                boolean resume = (code == 206) && existing > 0;
                if (!resume) {
                    existing = 0L;
                }
                long contentLen = conn.getContentLength();
                long total = contentLen > 0 ? existing + contentLen : -1;

                raf = new RandomAccessFile(target, "rw");
                raf.seek(existing);

                InputStream in = new BufferedInputStream(conn.getInputStream(), 128 * 1024);
                byte[] buf = new byte[64 * 1024];
                long done = existing;
                long lastReport = 0L;
                int n;
                while ((n = in.read(buf)) > 0) {
                    raf.write(buf, 0, n);
                    done += n;
                    if (done - lastReport > 256 * 1024 || (total > 0 && done >= total)) {
                        lastReport = done;
                        l.onProgress(done, total);
                    }
                }
                in.close();
                raf.close();
                raf = null;

                if (total > 0 && target.length() != total) {
                    throw new IOException("文件长度不符（期望 " + total + "，实际 " + target.length() + "）");
                }
                l.onProgress(target.length(), total > 0 ? total : target.length());
                return;
            } catch (IOException e) {
                lastErr = e;
                if (raf != null) {
                    try {
                        raf.close();
                    } catch (IOException ignored) {
                    }
                }
                if (conn != null) {
                    conn.disconnect();
                }
                // 若服务器忽略 Range 返回 200，会在下一轮从头写
                boolean serverIgnoredRange = existing > 0;
                if (!serverIgnoredRange || attempt == 1) {
                    throw e;
                }
                existing = 0L;
                l.onLog("  服务器不支持断点续传，改为从头下载…");
            }
        }
        if (lastErr != null) {
            throw lastErr;
        }
        throw new IOException("未知下载错误");
    }
}
