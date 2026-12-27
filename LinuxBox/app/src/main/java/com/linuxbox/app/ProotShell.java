package com.linuxbox.app;

import android.content.Context;

import com.linuxbox.app.diagnostics.LogCenter;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 封装 proot 调用：拼装命令行、设置环境、流式读取输出。
 */
public final class ProotShell {

    public interface LineListener {
        void onLine(String line);
    }

    private ProotShell() {
    }

    /**
     * 构造 proot 启动命令。
     *
     * @param shellCmd      在容器内执行的 shell 命令
     * @param link2symlink  是否启用 --link2symlink（apt 硬链接兼容）
     */
    public static List<String> build(Context ctx, String shellCmd, boolean link2symlink) {
        File rootfs = Config.rootfsDir(ctx);
        List<String> c = new ArrayList<>();
        c.add(Config.prootBin(ctx).getAbsolutePath());
        if (Config.optKillOnExit) {
            c.add("--kill-on-exit");
        }
        if (link2symlink) {
            c.add("--link2symlink");
        }
        c.add("-0");
        c.add("-r");
        c.add(rootfs.getAbsolutePath());

        c.add("-b");
        c.add("/dev");
        c.add("-b");
        c.add("/proc");
        c.add("-b");
        c.add("/sys");
        c.add("-b");
        c.add("/dev/urandom:/dev/random");
        c.add("-b");
        c.add(rootfs.getAbsolutePath() + "/tmp:/dev/shm");

        File sdcard = new File("/storage/emulated/0");
        if (sdcard.exists()) {
            c.add("-b");
            c.add("/storage/emulated/0:/sdcard");
        }

        c.add("-w");
        c.add("/root");

        c.add("/usr/bin/env");
        c.add("-i");
        c.add("HOME=/root");
        c.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        c.add("TERM=xterm-256color");
        c.add("LANG=C.UTF-8");
        c.add("LC_ALL=C.UTF-8");
        c.add("DEBIAN_FRONTEND=noninteractive");

        c.add("/bin/bash");
        c.add("--login");
        c.add("-c");
        c.add(shellCmd);
        return c;
    }

    private static ProcessBuilder newBuilder(Context ctx, List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.remove("LD_PRELOAD");
        env.put("LD_LIBRARY_PATH", Config.libDir(ctx).getAbsolutePath());
        env.put("PROOT_NO_SECCOMP", "1");
        // Termux 版 proot 把这两个路径编译成了 com.termux 的私有目录，必须显式改写
        env.put("PROOT_TMP_DIR", Config.tmpDir(ctx).getAbsolutePath());
        env.put("PROOT_LOADER", Config.prootLoader(ctx).getAbsolutePath());
        env.put("TMPDIR", Config.tmpDir(ctx).getAbsolutePath());
        env.put("HOME", ctx.getFilesDir().getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        if (env.get("PATH") == null) {
            env.put("PATH", "/system/bin:/system/xbin:/system/sbin");
        }
        return pb;
    }

    /**
     * 执行命令并逐行回调输出（阻塞，需在后台线程调用）。
     */
    public static int run(Context ctx, String shellCmd, LineListener out) throws IOException, InterruptedException {
        return run(ctx, shellCmd, out, Config.optLink2Symlink);
    }

    public static int run(Context ctx, String shellCmd, LineListener out, boolean link2symlink)
            throws IOException, InterruptedException {
        List<String> cmd = build(ctx, shellCmd, link2symlink);
        ProcessBuilder pb = newBuilder(ctx, cmd);
        Process p = pb.start();

        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"), 8192);
        String line;
        while ((line = r.readLine()) != null) {
            if (out != null) {
                out.onLine(line);
            }
        }
        r.close();
        return p.waitFor();
    }

    /**
     * 启动一个常驻进程（例如 VNC 桌面服务），立即返回，不等待结束。
     *
     * proot 会跟踪它拉起的所有子进程，直到 tracee 全部退出才结束自己，
     * 所以后台任务不能用 {@link #run} 同步等待，否则读管道永远等不到 EOF。
     * 这里把输出交给后台线程持续排空，避免缓冲区写满把子进程卡死。
     */
    public static Process startBackground(Context ctx, String shellCmd, final LineListener out) throws IOException {
        List<String> cmd = build(ctx, shellCmd, Config.optLink2Symlink);
        ProcessBuilder pb = newBuilder(ctx, cmd);
        final Process p = pb.start();
        Thread drain = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader r = null;
                try {
                    r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (out != null && line.trim().length() > 0) {
                            out.onLine(line);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (r != null) {
                        try {
                            r.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }, "proot-drain");
        drain.setDaemon(true);
        drain.start();
        return p;
    }

    /** 捕获输出（用于安装后自检） */
    public static String runForOutput(Context ctx, String shellCmd, int timeoutMs)
            throws IOException, InterruptedException {
        List<String> cmd = build(ctx, shellCmd, Config.optLink2Symlink);
        ProcessBuilder pb = newBuilder(ctx, cmd);
        final StringBuilder sb = new StringBuilder();
        Process p = pb.start();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
        String line;
        while ((line = r.readLine()) != null) {
            sb.append(line).append('\n');
            if (sb.length() > 8192) {
                break;
            }
        }
        r.close();
        p.waitFor();
        return sb.toString();
    }

    // ---------------------------------------------------------------- 1.34.0 带日志的封装（LG-002）

    /**
     * 带日志的同步执行：命令、耗时、退出码写 shell.log，输出行同时写 channel 日志并回调界面。
     * 不改变原有 run() 行为；只给「需要留痕」的调用方用（安装、自检、修复），
     * 高频轮询类命令（剪贴板、窗口列表）仍走原名，避免把日志刷满。
     */
    public static int runLogged(Context ctx, String sessionId, String channel, String shellCmd,
                                LineListener out) throws IOException, InterruptedException {
        long t0 = System.currentTimeMillis();
        LogCenter.shell(ctx, sessionId, "exec[" + channel + "]: " + shellCmd);
        final Context app = ctx.getApplicationContext();
        final String sid = sessionId;
        final String ch = channel;
        int code = run(ctx, shellCmd, new LineListener() {
            @Override
            public void onLine(String line) {
                LogCenter.write(app, ch, sid, "out", line);
                if (out != null) {
                    out.onLine(line);
                }
            }
        });
        LogCenter.shell(ctx, sessionId, "exit=" + code + " in " + (System.currentTimeMillis() - t0) + "ms [" + channel + "]");
        return code;
    }

    /** 带日志的捕获执行：命令与结果摘要写 shell.log，完整输出写 channel 日志 */
    public static String runForOutputLogged(Context ctx, String sessionId, String channel,
                                            String shellCmd, int timeoutMs)
            throws IOException, InterruptedException {
        long t0 = System.currentTimeMillis();
        LogCenter.shell(ctx, sessionId, "exec[" + channel + "]: " + shellCmd);
        String out = runForOutput(ctx, shellCmd, timeoutMs);
        LogCenter.write(ctx, channel, sessionId, "out", out == null ? "" : out.trim());
        LogCenter.shell(ctx, sessionId, "done in " + (System.currentTimeMillis() - t0) + "ms [" + channel + "]");
        return out;
    }
}
