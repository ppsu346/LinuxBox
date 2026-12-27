package com.linuxbox.app;

import android.content.Context;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 1.15.5：桌面服务的「重启」动作抽出来一套公共实现。
 *
 * 之前的重建逻辑写在 MainActivity 里，只有「回首页 → 再进桌面」这一条路能重建桌面；
 * 在桌面里转屏就只能弹一句「回 App 再进桌面」。现在 DesktopActivity 也能直接调这里
 * 把 X / VNC 收掉、按新方向重新拉一份，转屏体验才对得上平板。
 *
 * 1.34.0：本类保留为「桌面进程底层工具」，生命周期编排统一由
 * {@link com.linuxbox.app.runtime.RuntimeManager} 负责（start/stop/restart/recover）。
 * 新代码不要再直接拼这套调用顺序。
 */
public final class DesktopService {

    private DesktopService() {
    }

    /**
     * 5901 上有没有活的 VNC 服务（只读 /proc/net/tcp，不建立任何 TCP 连接）。
     *
     * 1.35.0：原来用 Socket.connect() 连上就关，TigerVNC 会把「连上但没完成 RFB 握手」
     * 记为一次失败连接；健康检查每 15s 一次、启动阶段 waitPort 每 500ms 一次，
     * 累计到 BlacklistThreshold 就把 127.0.0.1 拉黑（默认一小时）。之后 VncClient 再也
     * 连不上，帧缓冲永远是空的，waitPainted 判定不了「首帧已画」，启动卡片常驻、画面全黑。
     * 改成查内核 LISTEN 表后，探测零连接、不触发黑名单；waitPort 也跟着不再有 500ms 超时开销。
     */
    public static boolean portOpen() {
        final String hexPort = Integer.toHexString(Config.VNC_PORT).toUpperCase();
        boolean readable = false;
        for (String path : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            java.io.BufferedReader r = null;
            try {
                r = new java.io.BufferedReader(new java.io.FileReader(path), 1024);
                r.readLine(); // 表头
                String line;
                while ((line = r.readLine()) != null) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length < 4) {
                        continue;
                    }
                    int colon = f[1].lastIndexOf(':');
                    if (colon < 0 || !hexPort.equalsIgnoreCase(f[1].substring(colon + 1))) {
                        continue;
                    }
                    if ("0A".equalsIgnoreCase(f[3])) { // TCP_LISTEN
                        return true;
                    }
                }
                readable = true;
            } catch (Exception ignored) {
                // 某些 ROM 会限制 /proc/net，交给下面的兜底
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (readable) {
            return false; // 表读到了但没监听，不需要再连一次
        }
        // 兜底：/proc/net 完全不可读时才退回连接探测（仅一次，不参与高频巡检）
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

    /**
     * 等端口变成期望状态，返回是否等到了。
     *
     * @param want   true = 等它起来，false = 等它退出
     * @param seconds 最多等多少秒
     */
    public static boolean waitPort(boolean want, int seconds, Waiter onTick) {
        int n = seconds * 2;
        for (int i = 0; i < n; i++) {
            if (portOpen() == want) {
                return true;
            }
            if (onTick != null) {
                onTick.tick(i / 2);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return portOpen() == want;
    }

    public interface Waiter {
        void tick(int seconds);
    }

    /**
     * 收掉当前的 X / VNC / 桌面进程。
     *
     * 和 MainActivity 里那份一样：proot 不做 PID 隔离，App 与容器同 uid，所以直接在本机
     * pkill + 扫 /proc 就能杀干净。用 -x 精确匹配进程名，避免把 adb shell 之类同样带
     * 关键字的命令行误杀（之前 -f 全匹配把自己那条 shell 也杀了，exit 137）。
     */
    public static void killAll() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "PATH=/system/bin:/system/xbin; export PATH; "
                            + "for n in Xtigervnc Xvnc vncserver xfdesktop xfce4-session "
                            + "xfsettingsd xfwm4 xfce4-panel xterm xcompmgr; do "
                            + "  pkill -x \"$n\" 2>/dev/null; done; "
                            // 1.25.3：以前这里逐个读 /proc/<pid>/cmdline 再 tr。真机实测会卡死 ——
                            // 有一次 tr 停在 R 空转，killAll 永不返回，重建线程卡在"起会话"，
                            // 卡片一直停在「约 1 分钟」不动（转屏/重排全部失效）。
                            // 改成 ps 列一遍进程表再按 PID 杀，不会有读不完的输入。
                            + "ps -A -o PID,ARGS 2>/dev/null "
                            + "| grep -E 'menubar[.]py|dock[.]py|Xtigervnc|Xvnc :[0-9]|vncserver' "
                            + "| grep -v 'system/bin' "
                            + "| while read pid args; do kill -9 \"$pid\" 2>/dev/null; done; "
                            + "echo KILLED"});
            // 兜底：最多等 8 秒就强制收掉，绝不让一次收进程把整个重建拖死
            if (!p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 1.16.0：清掉上一次会话遗留的桌面组件（xfdesktop / xfwm4 / xcompmgr …）。
     *
     * 每次重建桌面，旧会话的组件偶尔会留在后台：它们已经失去了自己的 X，却一直占着内存，
     * 还可能在新 X 上重复画壁纸。清理只能在 App 侧做 —— 在 proot 里 `pgrep`/`kill` 拿到的是
     * 映射出来的假 PID，杀掉的是空气（真机实测：proot 里 kill -9 之后进程还在）。
     */
    public static void killOrphans() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "PATH=/system/bin:/system/xbin; export PATH; "
                            + "for n in xfdesktop xfwm4 xcompmgr xfce4-panel xfsettingsd; do "
                            + "  pkill -9 -x \"$n\" 2>/dev/null; done; echo OK"});
            p.waitFor();
        } catch (Exception ignored) {
        }
    }

    /** 清掉残留的 X 锁文件（旧 X 被杀但锁没删时，新 X 会拒绝启动） */
    public static void clearXLock(Context c) {
        try {
            File rootfs = Config.rootfsDir(c);
            new File(rootfs, "tmp/.X1-lock").delete();
            new File(rootfs, "tmp/.X11-unix/X1").delete();
            new File(rootfs, "tmp/.X11-unix/X1.lock").delete();
        } catch (Exception ignored) {
        }
    }
}
