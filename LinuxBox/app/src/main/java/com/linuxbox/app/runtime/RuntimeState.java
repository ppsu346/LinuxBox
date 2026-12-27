package com.linuxbox.app.runtime;

/**
 * 1.34.0（RT-001）：运行时统一状态。
 *
 * 以前「桌面在不在跑」只靠 5901 端口是否可连 + 两个 SharedPreferences 字符串拼凑，
 * 既分不清"正在启动"和"启动失败"，也没法把失败原因告诉调用方。现在所有生命周期动作
 * 都围绕这个状态机走：
 *
 * <pre>
 * STOPPED → PREPARING → STARTING → RUNNING
 *                                  ├→ DEGRADED
 *                                  ↓
 *                                STOPPING → STOPPED
 * 任意阶段失败 → FAILED → RECOVERING → STARTING
 * </pre>
 *
 * RUNNING 代表「端口可连 + 进程与健康检查通过」，不等于启动脚本返回。
 */
public enum RuntimeState {
    STOPPED,
    PREPARING,
    STARTING,
    RUNNING,
    DEGRADED,
    STOPPING,
    FAILED,
    RECOVERING;

    /** 是否有会话在进行 / 已就绪（含降级） */
    public boolean isActive() {
        return this == PREPARING || this == STARTING || this == RUNNING
                || this == DEGRADED || this == RECOVERING;
    }

    public boolean isBusy() {
        return this == PREPARING || this == STARTING || this == STOPPING || this == RECOVERING;
    }

    public String label() {
        switch (this) {
            case STOPPED: return "未运行";
            case PREPARING: return "准备中";
            case STARTING: return "启动中";
            case RUNNING: return "运行中";
            case DEGRADED: return "降级运行";
            case STOPPING: return "停止中";
            case FAILED: return "启动失败";
            case RECOVERING: return "恢复中";
            default: return name();
        }
    }
}
