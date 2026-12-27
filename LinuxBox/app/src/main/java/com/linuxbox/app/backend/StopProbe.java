package com.linuxbox.app.backend;

/**
 * 1.35.0（RT-002）：停止后的实际进程 / 端口复检快照。
 *
 * 1.34.0 的 stopAll 只看 5901 端口是否关闭，端口关了就置 STOPPED 并清 runningFlavor；
 * 但「pkill 命令没跑成」「端口关了而 X/VNC/proot 还活着」「ps 执行失败无法确认」
 * 都会被误判成完全停止，下一次启动就会和残留进程抢 :1 / 5901。
 *
 * 本快照把判定拆成三层：停止命令是否执行成功（由 stopProcesses 返回值给出）、
 * 端口是否关闭、实际活进程是否清零；任何一层不可确认都不算 clean。
 */
public final class StopProbe {

    /** 成功取到 ps 进程列表；false 表示状态无法确认 */
    public final boolean psOk;
    public final boolean portOpen;
    /** 桌面相关活进程数（X/VNC、XFCE 组件、dock/menubar、桌面 proot 会话等） */
    public final int desktopResidual;
    /** 全部 proot 活进程数；-1 表示本次不检查（stop 而非 stopAll） */
    public final int prootResidual;
    public final boolean checkAllProot;
    /** 残留进程明细（最多若干行，已截断，供日志与诊断文件使用） */
    public final String details;

    public StopProbe(boolean psOk, boolean portOpen, int desktopResidual,
                     int prootResidual, boolean checkAllProot, String details) {
        this.psOk = psOk;
        this.portOpen = portOpen;
        this.desktopResidual = desktopResidual;
        this.prootResidual = prootResidual;
        this.checkAllProot = checkAllProot;
        this.details = details == null ? "" : details;
    }

    /** 确认干净：ps 可用 + 端口关闭 + 桌面进程清零 +（stopAll 时）全部 proot 清零 */
    public boolean clean() {
        return psOk && !portOpen && desktopResidual == 0
                && (!checkAllProot || prootResidual == 0);
    }

    public String toText() {
        return "psOk=" + psOk + " port5901=" + (portOpen ? "OPEN" : "CLOSED")
                + " desktopResidual=" + desktopResidual
                + " prootResidual=" + (checkAllProot ? prootResidual : "-")
                + " clean=" + clean()
                + (details.isEmpty() ? "" : " details=[" + details + "]");
    }

    @Override
    public String toString() {
        return toText();
    }
}
