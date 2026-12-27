package com.linuxbox.app.runtime;

import android.content.Context;

import com.linuxbox.app.Config;

/**
 * 1.34.0（RT-002）：一次运行时操作的输入参数。
 *
 * 所有发行版、所有入口（首页进入桌面 / 转屏重建 / 恢复）都只传这一份配置，
 * 不再各自拼 `sh /root/start-desktop.sh` 的命令行和超时时间。
 *
 * 1.35.0（RT-003）：启动拆成三个独立超时阶段：
 *   launch   —— 拉起 proot 桌面会话（会话进程出现）
 *   vnc      —— 等待 VNC 5901 端口可连
 *   desktop  —— 端口通后等待 XFCE / Dock / 顶栏组件加载
 * 三者默认由历史总超时派生，总时长仍与 1.33.7 / 1.34.0 一致（首页 175s、转屏 220s）。
 */
public final class RuntimeConfig {

    /** 当前选中的系统 id（ubuntu / mint / cachy） */
    public final String flavorId;
    /** 桌面几何，如 2560x1600 */
    public final String geometry;
    /** 桌面色深 DPI，如 128 */
    public final String dpi;
    /** 等待桌面就绪的总上限（秒）。首页进入默认 175，转屏重建 220 */
    public final int timeoutSeconds;
    /** 轮询间隔（毫秒） */
    public final int pollMillis;
    /** 阶段 1：拉起 proot 桌面会话的超时（秒） */
    public final int launchTimeoutSeconds;
    /** 阶段 2：等待 VNC 5901 端口可连的超时（秒） */
    public final int vncTimeoutSeconds;
    /** 阶段 3：端口通后等待桌面组件加载的超时（秒） */
    public final int desktopTimeoutSeconds;

    public RuntimeConfig(String flavorId, String geometry, String dpi, int timeoutSeconds, int pollMillis) {
        this(flavorId, geometry, dpi, timeoutSeconds, pollMillis,
                defaultLaunch(timeoutSeconds),
                defaultVnc(timeoutSeconds),
                defaultDesktop(timeoutSeconds));
    }

    private static int defaultLaunch(int total) {
        return clamp(total / 5, 15, 30);
    }

    private static int defaultDesktop(int total) {
        return clamp(total / 4, 20, 45);
    }

    private static int defaultVnc(int total) {
        // VNC 吃掉剩余预算；极端小超时下至少留 5 秒
        return Math.max(5, total - defaultLaunch(total) - defaultDesktop(total));
    }

    /** RT-003：显式指定三阶段超时（排障 / 真机验收时可用） */
    public RuntimeConfig(String flavorId, String geometry, String dpi, int timeoutSeconds, int pollMillis,
                         int launchTimeoutSeconds, int vncTimeoutSeconds, int desktopTimeoutSeconds) {
        this.flavorId = flavorId;
        this.geometry = geometry;
        this.dpi = dpi;
        this.launchTimeoutSeconds = Math.max(1, launchTimeoutSeconds);
        this.vncTimeoutSeconds = Math.max(1, vncTimeoutSeconds);
        this.desktopTimeoutSeconds = Math.max(1, desktopTimeoutSeconds);
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds
                : this.launchTimeoutSeconds + this.vncTimeoutSeconds + this.desktopTimeoutSeconds;
        this.pollMillis = pollMillis <= 0 ? 500 : pollMillis;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * 按当前选中系统与当前屏幕方向构造。
     *
     * RT-003 排障钩子：SharedPreferences("linuxbox") 的 debug_stage_timeouts =
     * "launch,vnc,desktop"（各 1~600 秒）可临时覆盖三阶段超时，默认空、完全不影响正常使用。
     * 真机验收超时分支后应清除该键。
     */
    public static RuntimeConfig forScreen(Context c, int timeoutSeconds) {
        int[] dbg = parseDebugTimeouts(c.getSharedPreferences("linuxbox", Context.MODE_PRIVATE)
                .getString("debug_stage_timeouts", ""));
        if (dbg != null) {
            return new RuntimeConfig(Config.flavorId(), Config.geometryForScreen(c), Config.dpiValue(),
                    dbg[0] + dbg[1] + dbg[2], 500, dbg[0], dbg[1], dbg[2]);
        }
        return new RuntimeConfig(Config.flavorId(), Config.geometryForScreen(c), Config.dpiValue(),
                timeoutSeconds, 500);
    }

    private static int[] parseDebugTimeouts(String s) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        String[] p = s.trim().split(",");
        if (p.length != 3) {
            return null;
        }
        int[] out = new int[3];
        try {
            for (int i = 0; i < 3; i++) {
                int v = Integer.parseInt(p[i].trim());
                if (v < 1 || v > 600) {
                    return null;
                }
                out[i] = v;
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    /** 与 {@link Config#wantedGeometry(Context)} 同格式：<geom>@<dpi> */
    public String wantedGeometry() {
        return geometry + "@" + dpi;
    }

    public RuntimeConfig withTimeoutSeconds(int seconds) {
        return new RuntimeConfig(flavorId, geometry, dpi, seconds, pollMillis);
    }

    public String timeoutsText() {
        return "launch=" + launchTimeoutSeconds + "s vnc=" + vncTimeoutSeconds
                + "s desktop=" + desktopTimeoutSeconds + "s total=" + timeoutSeconds + "s";
    }

    @Override
    public String toString() {
        return "flavor=" + flavorId + " geom=" + geometry + " dpi=" + dpi + " " + timeoutsText();
    }
}
