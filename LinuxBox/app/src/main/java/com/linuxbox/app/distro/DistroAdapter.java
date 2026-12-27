package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Installer;
import com.linuxbox.app.installer.SystemIntegrity;

/**
 * 1.34.0（P4 / DI-001~DI-007）：发行版适配层统一接口。
 *
 * 目标：把「Ubuntu / Mint / CachyOS 到底哪里不一样」收拢到三个适配器里，
 * 调用方只认这个接口，不再到处写 if (flavor.isApt()) / if ("cachy".equals(id))。
 * 这一阶段只收拢入口与差异，不改写各发行版已有的 Shell 脚本（setup-desktop.sh /
 * start-desktop.sh 仍是 1.33.7 的行为，只是由适配器来选择与刷新）。
 */
public interface DistroAdapter {

    /** 发行版 id，对应 OsFlavor.id：ubuntu / mint / cachy */
    String flavorId();

    /** 包管理器标识：apt / pacman */
    String getPackageManager();

    /**
     * 系统完整性检查（rootfs 结构 + 桌面脚本 + 包管理器状态 + 本发行版特有的检查项）。
     * 只读，不修改任何文件。
     */
    SystemIntegrity.Report checkSystem(Context c);

    /** 某个包是否已安装（按 dpkg / pacman 的本地数据库判断，不启动 proot） */
    boolean checkPackage(Context c, String pkg);

    /** 安装一组包（异步，内部委托 Installer.installSoftware，完成回调走 cb） */
    void installPackage(Context c, Installer.Callback cb, String pkgs, String label);

    /**
     * 修复包管理器状态（安全修复：先确认无包管理进程）。
     *
     * @param deep true 时允许做较重的修复（如 dpkg --configure -a）；false 只清残留锁与 .part
     */
    SystemIntegrity.RepairResult repairPackageManager(Context c, SystemIntegrity.Sink sink, boolean deep);

    /** 刷新该发行版 rootfs 里的 App 层与桌面启动脚本；返回是否成功 */
    boolean prepareDesktop(Context c);

    /** 精简版桌面依赖（与 setup-desktop.sh 里的核心包列表保持一致，作为元数据入口） */
    String[] getDesktopDependencies();

    /** 完整版追加的常用软件包列表（与 setup-desktop.sh 的 EXTRA 一致） */
    String[] getFullDesktopDependencies();

    /** 拼出「安装一组包」的容器内 shell 命令（apt / pacman 差异集中在这里） */
    String buildInstallCommand(String pkgs, int total);
}
