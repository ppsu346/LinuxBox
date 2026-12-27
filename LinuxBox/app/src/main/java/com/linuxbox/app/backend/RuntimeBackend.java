package com.linuxbox.app.backend;

import android.content.Context;

import com.linuxbox.app.runtime.RuntimeConfig;
import com.linuxbox.app.runtime.RuntimeListener;

/**
 * 1.34.0：运行时后端统一接口。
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
     * @param l 可为 null；每秒回调一次 onTick(已等待秒数)
     */
    boolean waitPort(boolean want, int seconds, RuntimeListener l);

    /** 拉起桌面会话（后台进程，立即返回） */
    void launch(Context c, RuntimeConfig cfg, String sessionId, RuntimeListener l);

    /** 启动后等待桌面就绪（端口可连 + 关键进程检查），期间回调进度 / tick */
    boolean waitReady(Context c, RuntimeConfig cfg, RuntimeListener l);

    /**
     * 收掉桌面相关进程。
     *
     * @param allSessions true = 连同三套系统的全部 proot 会话一起收掉（切换系统 / 安装前）
     */
    void stopProcesses(Context c, boolean allSessions);

    /** 清理旧会话遗留的桌面组件（不动 X / VNC） */
    void killOrphans(Context c);

    /** 清理残留的桌面 proot 会话（无主的 start-desktop.sh），避免与本次启动抢 :1 / 5901 */
    void killStaleDesktopSessions(Context c);

    /** 清理残留 X 锁文件 */
    void clearLocks(Context c);
}
