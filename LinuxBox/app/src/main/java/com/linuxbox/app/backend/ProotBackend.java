package com.linuxbox.app.backend;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.DesktopService;
import com.linuxbox.app.ProotShell;
import com.linuxbox.app.runtime.RuntimeConfig;
import com.linuxbox.app.runtime.RuntimeListener;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 1.34.0（RT-002~006）：Proot 后端 —— 把 1.33.7 散在 MainActivity / DesktopActivity /
 * DesktopService 里的「起 proot、杀进程、清锁、等端口」实现收拢到一处。
 *
 * 行为参数与 1.33.7 保持一致：
 *   - 启动命令：sh /root/start-desktop.sh <geom> <dpi>
 *   - 端口探测：127.0.0.1:5901，连接超时 500ms
 *   - 等端口：1s 一拍；进度回调 5 秒一次
 *   - 进程清理：pkill -x 精确名 + ps 列表按 PID kill -9（避开 system/bin 自身）
 */
public final class ProotBackend implements RuntimeBackend {

    /** 与 stopProcesses 的 pkill 名单保持一致，用于停止后复检活进程 */
    private static final Set<String> DESKTOP_NAMES = new HashSet<String>(Arrays.asList(
            "Xtigervnc", "Xvnc", "vncserver", "xfdesktop", "xfce4-session",
            "xfsettingsd", "xfwm4", "xfce4-panel", "xterm", "xcompmgr"));
    /** 命令行特征：桌面 Python 组件 / 桌面 proot 会话 / VNC 包装 */
    private static final Pattern DESKTOP_ARGS = Pattern.compile(
            "menubar[.]py|dock[.]py|linuxbox-clipd[.]py|audiod[.]py|start-desktop[.]sh|vncserver");
    /** RT-003：启动阶段桌面 Python 组件匹配 */
    private static final Pattern DOCK_PY = Pattern.compile("dock[.]py");
    private static final Pattern MENUBAR_PY = Pattern.compile("menubar[.]py");

    @Override
    public String id() {
        return "proot";
    }

    @Override
    public boolean isAvailable(Context c) {
        return Config.prootBin(c).exists() && Config.prootLoader(c).exists();
    }

    @Override
    public boolean portOpen() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", Config.VNC_PORT), 500);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public boolean waitPort(boolean want, int seconds, RuntimeListener l, AtomicBoolean cancel) {
        int n = seconds * 2;
        for (int i = 0; i < n; i++) {
            if (cancel != null && cancel.get()) {
                return false;
            }
            if (portOpen() == want) {
                return true;
            }
            if (!want && l != null) {
                l.onTick(i / 2);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return portOpen() == want;
    }

    @Override
    public void launch(Context c, RuntimeConfig cfg, String sessionId, RuntimeListener l) {
        final RuntimeListener out = l;
        // 会话 id 通过环境变量传给容器脚本，脚本日志与 App 侧日志可关联（LG-004）
        String cmd = "LB_SESSION=" + (sessionId == null ? "-" : sessionId)
                + " sh " + Config.DESKTOP_START_SH + " " + cfg.geometry + " " + cfg.dpi;
        RuntimeLog.write(c, sessionId, "proot", "launch: " + cmd);
        try {
            final Context app = c.getApplicationContext();
            final String sid = sessionId;
            ProotShell.startBackground(c, cmd, new ProotShell.LineListener() {
                @Override
                public void onLine(String line) {
                    // 1.34.0（P3 / LG-002）：桌面启动脚本输出同步落 desktop.log，便于排查启动/自愈
                    com.linuxbox.app.diagnostics.LogCenter.desktop(app, sid, line);
                    if (out != null) {
                        out.onLog(line);
                    }
                }
            });
        } catch (Exception e) {
            RuntimeLog.write(c, sessionId, "proot", "launch failed: " + e);
            if (out != null) {
                out.onLog("✗ 拉起 proot 失败：" + e.getMessage());
            }
        }
    }

    @Override
    public boolean waitReady(Context c, RuntimeConfig cfg, RuntimeListener l, AtomicBoolean cancel) {
        // 与 1.33.7 MainActivity 相同的等待节奏：每秒一次，每 5 秒报一次进度
        for (int i = 0; i < cfg.timeoutSeconds; i++) {
            if (cancel != null && cancel.get()) {
                return false;
            }
            if (portOpen()) {
                return true;
            }
            if (l != null) {
                if (i % 5 == 0) {
                    l.onProgress(8 + Math.min(88, i / 2), "启动桌面服务 " + (i + 1) + "s");
                }
                l.onTick(i);
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return portOpen();
    }

    @Override
    public boolean stopProcesses(Context c, boolean allSessions) {
        // 1.16.0 / 1.15.1 的老实现保持不变（pkill 精确名 + ps 列表按 PID 杀，不做 /proc 读取）
        String cmd = "PATH=/system/bin:/system/xbin; export PATH; "
                + "for n in Xtigervnc Xvnc vncserver xfdesktop xfce4-session "
                + "xfsettingsd xfwm4 xfce4-panel xterm xcompmgr; do "
                + "  pkill -x \"$n\" 2>/dev/null; done; "
                + "ps -A -o PID,ARGS 2>/dev/null "
                + "| grep -E 'menubar[.]py|dock[.]py|Xtigervnc|Xvnc :[0-9]|vncserver|start-desktop[.]sh|linuxbox-clipd[.]py|audiod[.]py' "
                + "| grep -v 'system/bin' "
                + "| while read pid args; do kill -9 \"$pid\" 2>/dev/null; done; "
                + "echo KILLED";
        if (allSessions) {
            cmd += "; for d in ubuntu mint cachy; do "
                    + "  ps -A -o PID,ARGS 2>/dev/null | grep -F \"linux/sys/$d\" "
                    + "  | grep -v 'system/bin' | while read pid args; do kill -9 \"$pid\" 2>/dev/null; done; "
                    + "done; echo ALL_KILLED";
        }
        return runShell(c, cmd, 8);
    }

    @Override
    public StopProbe probeStopState(Context c, boolean allSessions) {
        String ps = readPsWithPid(c);
        boolean psOk = ps.length() > 0;
        boolean port = portOpen();
        int desktop = 0;
        int proot = 0;
        StringBuilder details = new StringBuilder();
        if (psOk) {
            for (String ln : ps.split("\n")) {
                String t = ln.trim();
                // 跳过表头、僵尸行（"[name]"）与本次 probe 自身命令
                if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")
                        || t.contains("ps -A -o PID,NAME,ARGS")) {
                    continue;
                }
                int sp = t.indexOf(' ');
                if (sp < 0) {
                    continue;
                }
                String pid = t.substring(0, sp);
                String rest = t.substring(sp + 1).trim();
                int sp2 = rest.indexOf(' ');
                String name = sp2 < 0 ? rest : rest.substring(0, sp2);
                String args = sp2 < 0 ? "" : rest.substring(sp2 + 1).trim();
                boolean isDesktop = DESKTOP_NAMES.contains(name) || DESKTOP_ARGS.matcher(args).find();
                boolean isProot = "proot".equals(name);
                if (!isDesktop && !(allSessions && isProot)) {
                    continue;
                }
                if (isDesktop) {
                    desktop++;
                }
                if (allSessions && isProot) {
                    proot++;
                }
                if (details.length() > 0) {
                    details.append('\n');
                }
                String one = (pid + " " + name + " " + args).trim();
                if (one.length() > 140) {
                    one = one.substring(0, 140);
                }
                details.append(one);
                if (details.length() > 1800) {
                    break;
                }
            }
        }
        return new StopProbe(psOk, port, desktop, allSessions ? proot : -1, allSessions,
                details.toString());
    }

    @Override
    public LaunchProbe probeLaunchState(Context c) {
        String ps = readPsWithPid(c);
        boolean psOk = ps.length() > 0;
        boolean session = false;
        int x = 0, wm = 0, desk = 0, dock = 0, menubar = 0, panel = 0;
        StringBuilder details = new StringBuilder();
        if (psOk) {
            for (String ln : ps.split("\n")) {
                String t = ln.trim();
                if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")
                        || t.contains("ps -A -o PID,NAME,ARGS")) {
                    continue;
                }
                int sp = t.indexOf(' ');
                if (sp < 0) {
                    continue;
                }
                String pid = t.substring(0, sp);
                String rest = t.substring(sp + 1).trim();
                int sp2 = rest.indexOf(' ');
                String name = sp2 < 0 ? rest : rest.substring(0, sp2);
                String args = sp2 < 0 ? "" : rest.substring(sp2 + 1).trim();
                boolean hit = false;
                if (args.contains("start-desktop.sh")) {
                    session = true;
                    hit = true;
                }
                if ("Xtigervnc".equals(name) || "Xvnc".equals(name)) {
                    x++;
                    hit = true;
                } else if ("xfwm4".equals(name)) {
                    wm++;
                    hit = true;
                } else if ("xfdesktop".equals(name)) {
                    desk++;
                    hit = true;
                } else if ("xfce4-panel".equals(name)) {
                    panel++;
                    hit = true;
                } else if ("python3".equals(name)
                        && (ProotBackend.DOCK_PY.matcher(args).find()
                        || ProotBackend.MENUBAR_PY.matcher(args).find())) {
                    if (ProotBackend.DOCK_PY.matcher(args).find()) {
                        dock++;
                    }
                    if (ProotBackend.MENUBAR_PY.matcher(args).find()) {
                        menubar++;
                    }
                    hit = true;
                }
                if (hit) {
                    String one = (pid + " " + name + " " + args).trim();
                    if (one.length() > 140) {
                        one = one.substring(0, 140);
                    }
                    if (details.length() > 0) {
                        details.append('\n');
                    }
                    details.append(one);
                    if (details.length() > 1200) {
                        break;
                    }
                }
            }
        }
        return new LaunchProbe(psOk, session, x, wm, desk, dock, menubar, panel,
                details.toString());
    }

    @Override
    public void killOrphans(Context c) {
        runShell(c, "PATH=/system/bin:/system/xbin; export PATH; "
                + "for n in xfdesktop xfwm4 xcompmgr xfce4-panel xfsettingsd; do "
                + "  pkill -9 -x \"$n\" 2>/dev/null; done; echo OK", 4);
    }

    @Override
    public void killStaleDesktopSessions(Context c) {
        // 只清理桌面会话（命令行带 start-desktop.sh 的 proot / 包装 shell），
        // 不动终端会话或安装会话；grep -v 'system/bin' 排除这条命令自己的 shell。
        String cmd = "PATH=/system/bin:/system/xbin; export PATH; "
                + "ps -A -o PID,ARGS 2>/dev/null "
                + "| grep -E 'start-desktop[.]sh' "
                + "| grep -v 'system/bin' "
                + "| while read pid args; do kill -9 \"$pid\" 2>/dev/null; done; echo STALE_DONE";
        runShell(c, cmd, 6);
        RuntimeLog.write(c, null, "proot", "stale desktop sessions cleanup requested");
    }

    @Override
    public void clearLocks(Context c) {
        // 1.34.0：清三套系统的 X 锁 —— 切换系统时 Config.flavorId 已经先切成目标系统，
        // 只清"当前系统"会漏掉刚停掉那套的锁（老代码就是这么漏的）。
        // 只在调用方确认 5901 已关闭时才会走到这里，此时锁一定属于死掉的旧 X。
        try {
            boolean removed = false;
            StringBuilder where = new StringBuilder();
            for (com.linuxbox.app.OsFlavor f : com.linuxbox.app.OsFlavor.ALL) {
                File rootfs = Config.rootfsDir(c, f);
                boolean r = false;
                r |= deleteIfExists(new File(rootfs, "tmp/.X1-lock"));
                r |= deleteIfExists(new File(rootfs, "tmp/.X11-unix/X1"));
                r |= deleteIfExists(new File(rootfs, "tmp/.X11-unix/X1.lock"));
                if (r) {
                    removed = true;
                    where.append(f.id).append(' ');
                }
            }
            if (removed) {
                RuntimeLog.write(c, null, "proot", "cleared stale X lock: " + where.toString().trim());
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean deleteIfExists(File f) {
        return f.exists() && f.delete();
    }

    /** 执行清理命令，并如实返回命令是否跑完（1.35.0 / RT-002：失败必须留诊断） */
    private static boolean runShell(Context c, String cmd, int waitSeconds) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            if (!p.waitFor(waitSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                RuntimeLog.write(c, null, "stop-diag", "cleanup shell timed out after " + waitSeconds + "s");
                return false;
            }
            int code = p.exitValue();
            if (code != 0) {
                RuntimeLog.write(c, null, "stop-diag", "cleanup shell exit=" + code);
            }
            return code == 0;
        } catch (Exception e) {
            RuntimeLog.write(c, null, "stop-diag", "cleanup shell exception: " + e.getMessage());
            return false;
        }
    }

    /** 读取带 PID 的活进程列表；失败返回空串（由 StopProbe.psOk 体现"无法确认"） */
    private static String readPsWithPid(Context c) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "PATH=/system/bin:/system/xbin; export PATH; ps -A -o PID,NAME,ARGS 2>/dev/null"});
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            br.close();
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                RuntimeLog.write(c, null, "stop-diag", "ps probe timed out");
                return "";
            }
            return sb.toString();
        } catch (Exception e) {
            RuntimeLog.write(c, null, "stop-diag", "ps probe exception: " + e.getMessage());
            return "";
        }
    }

    /** 兼容旧调用：直接暴露底层端口探测（DesktopService 保留同语义） */
    public static boolean rawPortOpen() {
        return DesktopService.portOpen();
    }
}
