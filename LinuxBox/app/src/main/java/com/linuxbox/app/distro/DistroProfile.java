package com.linuxbox.app.distro;

import java.util.Arrays;

/**
 * 1.35.0（INS-003）：发行版适配层的「六项统一」元数据。
 *
 * 六项统一项（所有适配器都必须给出，且不允许把 apt 的处理套到 pacman）：
 *   1. 初始化流程          initFlow
 *   2. 软件包管理器检测    packageManagerDetection
 *   3. 软件源配置          sourcesConfig / sourcesMirror
 *   4. 用户和权限初始化    userAndPermissionInit
 *   5. 桌面启动命令        desktopLaunchCommand
 *   6. 系统健康检查        healthCheckEntry
 *
 * 另一项「包管理器标识」为 getPackageManager()（apt / pacman），
 * 锁路径 lockPaths 用于 INS-004 的锁检查与一致性自检。
 */
public final class DistroProfile {

    /** 统一初始化流程的六个步骤关键字（自检会核对） */
    public static final String[] INIT_STEPS = {
            "runtime", "image", "sources", "user", "desktop", "verify"
    };

    public final String flavorId;
    public final String packageManager;
    public final String initFlow;
    public final String packageManagerDetection;
    public final String sourcesConfig;
    public final String sourcesMirror;
    public final String userAndPermissionInit;
    public final String desktopLaunchCommand;
    public final String healthCheckEntry;
    public final String[] lockPaths;

    public DistroProfile(String flavorId, String packageManager, String initFlow,
                         String packageManagerDetection, String sourcesConfig, String sourcesMirror,
                         String userAndPermissionInit, String desktopLaunchCommand,
                         String healthCheckEntry, String[] lockPaths) {
        this.flavorId = flavorId;
        this.packageManager = packageManager;
        this.initFlow = initFlow;
        this.packageManagerDetection = packageManagerDetection;
        this.sourcesConfig = sourcesConfig;
        this.sourcesMirror = sourcesMirror;
        this.userAndPermissionInit = userAndPermissionInit;
        this.desktopLaunchCommand = desktopLaunchCommand;
        this.healthCheckEntry = healthCheckEntry;
        this.lockPaths = lockPaths == null ? new String[0] : lockPaths;
    }

    public boolean isApt() {
        return "apt".equals(packageManager);
    }

    /** 六项是否都填了、且初始化流程包含统一六步 */
    public boolean complete() {
        if (empty(flavorId) || empty(packageManager) || empty(initFlow)
                || empty(packageManagerDetection) || empty(sourcesConfig)
                || empty(userAndPermissionInit) || empty(desktopLaunchCommand)
                || empty(healthCheckEntry) || lockPaths.length == 0) {
            return false;
        }
        for (String step : INIT_STEPS) {
            if (!initFlow.contains(step)) {
                return false;
            }
        }
        return true;
    }

    /** 软件源路径是否与包管理器匹配（防止把 apt 源写到 pacman 系统，反之亦然） */
    public boolean sourcesMatchManager() {
        if (isApt()) {
            return sourcesConfig.startsWith("etc/apt/");
        }
        return sourcesConfig.startsWith("etc/pacman.d/");
    }

    /** 锁路径是否与包管理器匹配 */
    public boolean locksMatchManager() {
        for (String p : lockPaths) {
            boolean aptLock = p.startsWith("var/lib/dpkg/") || p.startsWith("var/cache/apt/")
                    || p.startsWith("var/lib/apt/");
            boolean pacmanLock = p.startsWith("var/lib/pacman/");
            if (isApt() ? !aptLock : !pacmanLock) {
                return false;
            }
        }
        return true;
    }

    public String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("发行版 ").append(flavorId).append(" · ").append(packageManager).append('\n');
        sb.append("  初始化流程：").append(initFlow).append('\n');
        sb.append("  包管理器检测：").append(packageManagerDetection).append('\n');
        sb.append("  软件源配置：").append(sourcesConfig).append("（").append(sourcesMirror).append("）\n");
        sb.append("  用户与权限：").append(userAndPermissionInit).append('\n');
        sb.append("  桌面启动命令：").append(desktopLaunchCommand).append('\n');
        sb.append("  系统健康检查：").append(healthCheckEntry).append('\n');
        sb.append("  锁路径：").append(Arrays.toString(lockPaths)).append('\n');
        sb.append("  六项完整=").append(complete())
                .append(" 源匹配=").append(sourcesMatchManager())
                .append(" 锁匹配=").append(locksMatchManager());
        return sb.toString();
    }

    private static boolean empty(String s) {
        return s == null || s.isEmpty();
    }
}
