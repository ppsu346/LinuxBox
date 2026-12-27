package com.linuxbox.app.runtime;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 1.34.0（LG-001 / LG-003 / LG-005 起步）：
 * App 侧统一日志入口，落在 files/linux/logs/runtime.log，每行带时间、session 与标签。
 *
 * 目录约定（对齐 1.34.0 蓝图）：
 *   files/linux/logs/runtime.log     生命周期 / 桌面会话
 *   files/linux/logs/health.txt      最近一次健康检查
 *   files/linux/logs/runtime.log.1   轮转备份（>512KB 时）
 *
 * 不直接碰 rootfs，纯 App 私有目录 IO，失败时静默 —— 日志永远不能把主流程拖挂。
 */
public final class RuntimeLog {

    public static final String TAG = "runtime";
    public static final long MAX_BYTES = 512 * 1024;

    private RuntimeLog() {
    }

    public static File logsDir(Context c) {
        File d = new File(c.getFilesDir(), "linux/logs");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    public static File runtimeLog(Context c) {
        return new File(logsDir(c), "runtime.log");
    }

    /** 一次启动/停止/重启对应一个 session id，格式：yyyyMMdd-HHmmss-SSS */
    public static String newSessionId() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
    }

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    public static synchronized void write(Context c, String sessionId, String tag, String message) {
        if (c == null) {
            return;
        }
        try {
            File f = runtimeLog(c);
            rotateIfNeeded(f);
            Writer w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
            try {
                w.write(now() + " [" + (sessionId == null || sessionId.isEmpty() ? "-" : sessionId)
                        + "] [" + tag + "] " + message + "\n");
            } finally {
                w.close();
            }
        } catch (Exception ignored) {
        }
    }

    /** LG-005：超过上限就把当前日志挪成 .1，重新开一份 */
    private static void rotateIfNeeded(File f) {
        try {
            if (f.exists() && f.length() > MAX_BYTES) {
                File bak = new File(f.getParentFile(), f.getName() + ".1");
                //noinspection ResultOfMethodCallIgnored
                bak.delete();
                //noinspection ResultOfMethodCallIgnored
                f.renameTo(bak);
            }
        } catch (Exception ignored) {
        }
    }

    /** 把一段文本整体写到 logs/<name>（覆盖），用于健康检查结果等 */
    public static synchronized void writeReport(Context c, String name, String content) {
        if (c == null) {
            return;
        }
        try {
            File f = new File(logsDir(c), name);
            Writer w = new OutputStreamWriter(new FileOutputStream(f, false), "UTF-8");
            try {
                w.write(content);
            } finally {
                w.close();
            }
        } catch (Exception ignored) {
        }
    }
}
