package com.linuxbox.app.runtime;

import android.content.Context;

import com.linuxbox.app.Config;

/**
 * 1.34.0（RT-002）：一次运行时操作的输入参数。
 *
 * 所有发行版、所有入口（首页进入桌面 / 转屏重建 / 恢复）都只传这一份配置，
 * 不再各自拼 `sh /root/start-desktop.sh` 的命令行和超时时间。
 */
public final class RuntimeConfig {

    /** 当前选中的系统 id（ubuntu / mint / cachy） */
    public final String flavorId;
    /** 桌面几何，如 2560x1600 */
    public final String geometry;
    /** 桌面色深 DPI，如 128 */
    public final String dpi;
    /** 等待 5901 可连的上限（秒）。首页进入默认 175，转屏重建 220 */
    public final int timeoutSeconds;
    /** 轮询间隔（毫秒） */
    public final int pollMillis;

    public RuntimeConfig(String flavorId, String geometry, String dpi, int timeoutSeconds, int pollMillis) {
        this.flavorId = flavorId;
        this.geometry = geometry;
        this.dpi = dpi;
        this.timeoutSeconds = timeoutSeconds;
        this.pollMillis = pollMillis <= 0 ? 500 : pollMillis;
    }

    /** 按当前选中系统与当前屏幕方向构造 */
    public static RuntimeConfig forScreen(Context c, int timeoutSeconds) {
        return new RuntimeConfig(Config.flavorId(), Config.geometryForScreen(c), Config.dpiValue(),
                timeoutSeconds, 500);
    }

    /** 与 {@link Config#wantedGeometry(Context)} 同格式：<geom>@<dpi> */
    public String wantedGeometry() {
        return geometry + "@" + dpi;
    }

    public RuntimeConfig withTimeoutSeconds(int seconds) {
        return new RuntimeConfig(flavorId, geometry, dpi, seconds, pollMillis);
    }

    @Override
    public String toString() {
        return "flavor=" + flavorId + " geom=" + geometry + " dpi=" + dpi + " timeout=" + timeoutSeconds + "s";
    }
}
