package com.linuxbox.app.backend;

import java.util.regex.Pattern;

/**
 * 1.35.0（RT-003）：启动三阶段的进程快照。
 *
 * 与 StopProbe 相对：StopProbe 回答「停干净了吗」，LaunchProbe 回答
 *   - launched()     : proot 桌面会话是否已拉起（launch 阶段）
 *   - desktopReady() : VNC / XFCE / Dock / 顶栏是否加载完成（desktop 阶段）
 *
 * 解析 ps -A -o PID,NAME,ARGS，跳过表头、僵尸行（"[...]"）和探测命令自身；
 * 只用活进程，不读 /proc，保持与 1.34.0 真机一致的兼容性。
 */
public final class LaunchProbe {

    private static final Pattern DOCK_PY = Pattern.compile("dock[.]py");
    private static final Pattern MENUBAR_PY = Pattern.compile("menubar[.]py");

    public final boolean psOk;
    /** proot 会话或其它 shell 正在跑 /root/start-desktop.sh */
    public final boolean sessionProcess;
    /** Xtigervnc + Xvnc 活进程数 */
    public final int xProc;
    public final int wm;
    public final int desk;
    public final int dock;
    public final int menubar;
    public final int panel;
    public final String details;

    public LaunchProbe(boolean psOk, boolean sessionProcess, int xProc, int wm, int desk,
                       int dock, int menubar, int panel, String details) {
        this.psOk = psOk;
        this.sessionProcess = sessionProcess;
        this.xProc = xProc;
        this.wm = wm;
        this.desk = desk;
        this.dock = dock;
        this.menubar = menubar;
        this.panel = panel;
        this.details = details;
    }

    /** launch 阶段：确认桌面会话进程已真正创建（不是仅 launch() 调用没抛异常） */
    public boolean launched() {
        return psOk && sessionProcess;
    }

    /** desktop 阶段：VNC + 窗口管理器 + 桌面/任务栏/顶栏至少一项到位，且无重复组件 */
    public boolean desktopReady() {
        return psOk && xProc == 1 && wm == 1
                && (desk >= 1 || dock >= 1 || menubar >= 1 || panel >= 1)
                && desk <= 1 && dock <= 1 && menubar <= 1 && panel <= 1;
    }

    public String toText() {
        return "psOk=" + psOk + " session=" + sessionProcess + " x=" + xProc + " wm=" + wm
                + " desk=" + desk + " dock=" + dock + " menubar=" + menubar + " panel=" + panel;
    }

    public String missing() {
        StringBuilder sb = new StringBuilder();
        if (!psOk) {
            return "ps 进程扫描失败";
        }
        if (xProc < 1) {
            sb.append("Xtigervnc/Xvnc 未运行 ");
        } else if (xProc > 1) {
            sb.append("X/VNC 重复 ").append(xProc).append(" 个 ");
        }
        if (wm < 1) {
            sb.append("xfwm4 未运行 ");
        } else if (wm > 1) {
            sb.append("xfwm4 重复 ").append(wm).append(" 个 ");
        }
        if (desk + dock + menubar + panel < 1) {
            sb.append("xfdesktop / dock / 顶栏均未运行");
        }
        return sb.toString().trim();
    }
}
