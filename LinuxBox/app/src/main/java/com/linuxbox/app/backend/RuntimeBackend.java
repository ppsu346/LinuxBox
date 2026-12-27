package com.linuxbox.app.backend;

import android.content.Context;

import com.linuxbox.app.runtime.RuntimeConfig;
import com.linuxbox.app.runtime.RuntimeListener;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 1.34.0：运行时后端统一接口。
 * 1.35.0（RT-001）：waitPort / waitReady 增加取消令牌，新的生命周期操作到来时可以
 * 立刻叫停正在等端口 / 等就绪的旧操作，不必等满超时。
 *
 * 1.34.0 只落地 ProotBackend（接管 1.33.7 现有实现）；
 * VM Backend 仅预留此接口，不进入默认运行路径（见 2.0 蓝图）。
 */
public interface RuntimeBackend {

    /** 后端标识：proot / vm */
    String id();

    /** 当前设备 / 系统下该后端是否可用 */
    boolean isAvailable(Context c);

    /** 5901 端口现在是否可连 */
    boolean portOpen();

    /**
     * 等待端口变为期望状态。
     *
     * @param l      可为 null；每秒回调一次 onTick(已等待秒数)
     * @param cancel 可为 null；为 true 时立即返回 false（1.35.0 / RT-001）
     */
    boolean waitPort(boolean want, int seconds, RuntimeListener l, AtomicBoolean cancel);

    /** 拉起桌面会话（后台进程，立即返回） */
    void launch(Context c, RuntimeConfig cfg, String sessionId, RuntimeListener l);

    /**
     * 启动后等待桌面就绪（端口可连 + 关键进程检查），期间回调进度 / tick。
     *
     * @param cancel 可为 null；为 true 时立即返回 false（1.35.0 / RT-001）
     */
    boolean waitReady(Context c, RuntimeConfig cfg, RuntimeListener l, AtomicBoolean cancel);

    /**
     * 收掉桌面相关进程。
     *
     * @param allSessions true = 连同三套系统的全部 proot 会话一起收掉（切换系统 / 安装前）
     * @return 停止命令是否成功执行完毕（false = 超时或执行异常）；注意命令成功不等于进程已清零，
     *         调用方必须再用 {@link #probeStopState(Context, boolean)} 复检实际状态
     */
    boolean stopProcesses(Context c, boolean allSessions);

    /**
     * 1.35.0（RT-002）：重新检查实际进程与端口状态，作为「能否置 STOPPED」的唯一依据。
     *
     * @param allSessions 与 stopProcesses 同义；true 时同时统计所有 proot 会话
     */
    StopProbe probeStopState(Context c, boolean allSessions);

    /**
     * 1.35.0（RT-003）：检查启动三阶段的进程就绪情况（会话 / X+VNC / XFCE+Dock）。
     */
    LaunchProbe probeLaunchState(Context c);

    /** 清理旧会话遗留的桌面组件（不动 X / VNC） */
    void killOrphans(Context c);

    /** 清理残留的桌面 proot 会话（无主的 start-desktop.sh），避免与本次启动抢 :1 / 5901 */
    void killStaleDesktopSessions(Context c);

    /** 清理残留 X 锁文件 */
    void clearLocks(Context c);
}
