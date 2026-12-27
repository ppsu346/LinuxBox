package com.linuxbox.app.runtime;

/**
 * 1.35.0（RT-004）：运行状态与实际系统状态同步的三层实测快照。
 *
 * <pre>
 * Runtime —— proot 桌面会话进程 + rootfs / Linux 初始化（bash、os-release、启动脚本）
 * Display —— X/VNC 进程 + 5901 端口
 * Desktop —— XFCE（xfwm4 / xfdesktop）、Dock、顶栏等桌面组件
 * </pre>
 *
 * 不再仅凭 VNC 端口开放就判定完整桌面正常：运行状态由三层共同推导，
 * 任一层异常都会把 RUNNING 同步为 DEGRADED（或会话完全消失时同步为 STOPPED）。
 */
public final class RuntimeLayers {

    public final LayerGrade runtime;
    public final LayerGrade display;
    public final LayerGrade desktop;
    public final String runtimeDetail;
    public final String displayDetail;
    public final String desktopDetail;
    public final long timeMs;

    public RuntimeLayers(LayerGrade runtime, String runtimeDetail,
                         LayerGrade display, String displayDetail,
                         LayerGrade desktop, String desktopDetail) {
        this.runtime = runtime == null ? LayerGrade.UNKNOWN : runtime;
        this.display = display == null ? LayerGrade.UNKNOWN : display;
        this.desktop = desktop == null ? LayerGrade.UNKNOWN : desktop;
        this.runtimeDetail = runtimeDetail == null ? "" : runtimeDetail;
        this.displayDetail = displayDetail == null ? "" : displayDetail;
        this.desktopDetail = desktopDetail == null ? "" : desktopDetail;
        this.timeMs = System.currentTimeMillis();
    }

    public static RuntimeLayers unknown() {
        return new RuntimeLayers(LayerGrade.UNKNOWN, "尚未检查",
                LayerGrade.UNKNOWN, "尚未检查",
                LayerGrade.UNKNOWN, "尚未检查");
    }

    public boolean allOk() {
        return runtime == LayerGrade.OK && display == LayerGrade.OK && desktop == LayerGrade.OK;
    }

    public boolean hasSignal() {
        return runtime != LayerGrade.UNKNOWN || display != LayerGrade.UNKNOWN
                || desktop != LayerGrade.UNKNOWN;
    }

    /** 三层实测对应的目标状态；返回 null 表示信息不足、不应改动状态 */
    public RuntimeState impliedState() {
        if (!hasSignal()) {
            return null;
        }
        if (allOk()) {
            return RuntimeState.RUNNING;
        }
        // Runtime + Display 同时异常：会话与显示都已消失，实际不是运行中
        if (runtime == LayerGrade.FAILED && display == LayerGrade.FAILED) {
            return RuntimeState.STOPPED;
        }
        // 其余任一层的异常/降级都只能算「降级运行」，由用户或恢复流程决定进一步动作
        return RuntimeState.DEGRADED;
    }

    public String summary() {
        return "Runtime=" + runtime.label() + " Display=" + display.label()
                + " Desktop=" + desktop.label();
    }

    public String toText() {
        return "[Runtime] " + runtime.mark() + " " + runtimeDetail + '\n'
                + "[Display] " + display.mark() + " " + displayDetail + '\n'
                + "[Desktop] " + desktop.mark() + " " + desktopDetail;
    }
}
