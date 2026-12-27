package com.linuxbox.app.diagnostics;

import android.content.Context;
import android.os.Build;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 1.34.0（P3 / LG-001~LG-005、LG-007）：日志中心。
 *
 * 所有日志都在 files/linux/logs/，每个通道一个文件、统一行格式、统一轮转：
 *   runtime.log    生命周期 / 桌面会话（由 {@link RuntimeLog} 写，本类复用同一份）
 *   installer.log  安装器 / 装软件 / 系统完整性修复
 *   desktop.log    桌面会话输出（start-desktop.sh 的 shell 输出）
 *   bridge.log     剪贴板 / 文件 / 音频桥（保留通道）
 *   shell.log      App 侧发起的 shell 命令（命令、耗时、退出码）—— LG-002
 *   crash.log      未捕获异常堆栈 —— 启动时由 {@link #installCrashHandler(Context)} 挂上
 *   health.txt / integrity-*.txt  健康检查与完整性报告（覆盖写）
 *
 * 每行格式：MM-dd HH:mm:ss.SSS [session] [tag] message
 * 单文件 > 512KB 轮转成 .1（RuntimeLog 同款策略）。
 */
public final class LogCenter {

    public static final String APP = "app";
    public static final String INSTALLER = "installer";
    public static final String DESKTOP = "desktop";
    public static final String BRIDGE = "bridge";
    public static final String SHELL = "shell";
    public static final String CRASH = "crash";

    public static final long MAX_BYTES = 512 * 1024;
    private static final Object LOCK = new Object();
    private static boolean crashInstalled = false;

    private LogCenter() {
    }

    // ---------------------------------------------------------------- 写

    /** 往指定通道追加一行（自动轮转、自动把换行替换成 " | "，保证一行一条） */
    public static void write(Context c, String channel, String sessionId, String tag, String message) {
        if (c == null) {
            return;
        }
        String ch = channel == null || channel.isEmpty() ? APP : channel;
        if ("runtime".equals(ch)) {
            RuntimeLog.write(c, sessionId, tag, message);
            return;
        }
        try {
            synchronized (LOCK) {
                File f = new File(RuntimeLog.logsDir(c), ch + ".log");
                rotateIfNeeded(f);
                Writer w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
                try {
                    w.write(now() + " [" + (sessionId == null || sessionId.isEmpty() ? "-" : sessionId)
                            + "] [" + tag + "] " + oneLine(message) + "\n");
                } finally {
                    w.close();
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static void app(Context c, String message) {
        write(c, APP, "-", "app", message);
    }

    public static void installer(Context c, String sessionId, String message) {
        write(c, INSTALLER, sessionId, "installer", message);
    }

    public static void desktop(Context c, String sessionId, String message) {
        write(c, DESKTOP, sessionId, "desktop", message);
    }

    public static void bridge(Context c, String sessionId, String message) {
        write(c, BRIDGE, sessionId, "bridge", message);
    }

    public static void shell(Context c, String sessionId, String message) {
        write(c, SHELL, sessionId, "shell", message);
    }

    /** 未捕获异常写 crash.log（含设备/版本信息） */
    public static void crash(Context c, Throwable t) {
        if (c == null || t == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("FATAL ").append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
            sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(" android=").append(Build.VERSION.RELEASE)
                    .append(" app=").append(Config.APP_VERSION)
                    .append(" flavor=").append(Config.flavorId()).append('\n');
            StackTraceElement[] st = t.getStackTrace();
            for (StackTraceElement e : st) {
                sb.append("  at ").append(e).append('\n');
            }
            Throwable cause = t.getCause();
            int depth = 0;
            while (cause != null && depth++ < 5) {
                sb.append("Caused by: ").append(cause).append('\n');
                for (StackTraceElement e : cause.getStackTrace()) {
                    sb.append("  at ").append(e).append('\n');
                }
                cause = cause.getCause();
            }
            write(c, CRASH, "-", "crash", sb.toString().replace('\n', ' '));
        } catch (Exception ignored) {
        }
    }

    /** 1.34.0：挂上全局未捕获异常处理器（幂等，可重复调用） */
    public static void installCrashHandler(final Context c) {
        if (crashInstalled) {
            return;
        }
        crashInstalled = true;
        final Context app = c.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                crash(app, e);
                if (prev != null) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    /** 测试用：写一条带堆栈的崩溃记录（不抛异常） */
    public static void crashMarker(Context c, String where) {
        crash(c, new RuntimeException("marker from " + where));
    }

    // ---------------------------------------------------------------- 导出诊断包（LG-007）

    /**
     * 打包诊断包：logs/ 下全部日志与报告 + install.log + install.state + device.txt。
     * 同步执行（日志总量很小），返回 zip 路径；失败返回 null。
     */
    public static File export(Context c) {
        File outDir = c.getExternalFilesDir("diagnostics");
        if (outDir == null) {
            outDir = new File(RuntimeLog.logsDir(c).getParentFile(), "diagnostics");
        }
        if (!outDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File zip = new File(outDir, "linuxbox-diag-" + stamp + ".zip");
        ZipOutputStream zos = null;
        try {
            synchronized (LOCK) {
                zos = new ZipOutputStream(new FileOutputStream(zip));
                File logs = RuntimeLog.logsDir(c);
                File[] fs = logs.listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        if (f.isFile() && !f.getName().endsWith(".zip")) {
                            addEntry(zos, f, "logs/" + f.getName());
                        }
                    }
                }
                File installLog = Config.logFile(c);
                if (installLog.exists()) {
                    addEntry(zos, installLog, "install.log");
                }
                File state = new File(Config.baseDir(c), "install.state");
                if (state.exists()) {
                    addEntry(zos, state, "install.state");
                }
                String device = deviceInfo(c);
                zos.putNextEntry(new ZipEntry("device.txt"));
                zos.write(device.getBytes("UTF-8"));
                zos.closeEntry();
            }
            return zip;
        } catch (Exception e) {
            write(c, APP, "-", "export", "diagnostics export failed: " + e);
            return null;
        } finally {
            if (zos != null) {
                try {
                    zos.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 诊断包内容摘要（给日志/测试断言用） */
    public static String deviceInfo(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("app=").append(Config.APP_VERSION).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("android=").append(Build.VERSION.RELEASE).append(" sdk=").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("abi=").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        sb.append("flavor=").append(Config.flavorId()).append('\n');
        sb.append("running_flavor=").append(Config.runningFlavor()).append('\n');
        sb.append("geometry=").append(Config.geometryForScreen(c)).append('\n');
        sb.append("logs_dir=").append(RuntimeLog.logsDir(c).getAbsolutePath()).append('\n');
        for (OsFlavor f : OsFlavor.ALL) {
            File r = Config.rootfsDir(c, f);
            sb.append("rootfs[").append(f.id).append("]=").append(r.exists() ? "present" : "absent")
                    .append(" installed=").append(Config.installed(c, f)).append('\n');
        }
        return sb.toString();
    }

    private static void addEntry(ZipOutputStream zos, File f, String name) {
        InputStream in = null;
        try {
            zos.putNextEntry(new ZipEntry(name));
            in = new FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
            zos.closeEntry();
        } catch (Exception ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 列出 logs 目录下的文件（测试/排查用） */
    public static String listLogs(Context c) {
        File[] fs = RuntimeLog.logsDir(c).listFiles();
        if (fs == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (File f : fs) {
            sb.append(f.getName()).append(' ').append(f.length()).append('\n');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 内部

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

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    /** 读小文本（供其它类做日志检查时用） */
    public static String tail(File f, int lines) {
        try {
            if (f == null || !f.exists()) {
                return "";
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            java.util.ArrayList<String> all = new java.util.ArrayList<String>();
            String line;
            while ((line = br.readLine()) != null) {
                all.add(line);
            }
            br.close();
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, all.size() - lines);
            for (int i = from; i < all.size(); i++) {
                sb.append(all.get(i)).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
