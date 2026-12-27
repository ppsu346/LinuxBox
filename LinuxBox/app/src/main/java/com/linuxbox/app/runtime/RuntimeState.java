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
 *                                         └→ ERROR（停止命令失败 / 进程或端口仍有残留）
 * 任意阶段失败 → FAILED → RECOVERING → STARTING
 * ERROR → RECOVERING → STOPPED / STARTING
 * </pre>
 *
 * RUNNING 代表「端口可连 + 进程与健康检查通过」，不等于启动脚本返回。
 * 1.35.0（RT-002）：STOPPED 只能由「停止命令成功 + 端口关闭 + 实际进程复检干净」得出；
 * 停止失败或进程状态无法确认时进入 ERROR，保留 runningFlavor 与诊断信息，
 * 经 RECOVERING 彻底清理后才能再次进入 STOPPED / STARTING。
 */
public enum RuntimeState {
    STOPPED,
    PREPARING,
    STARTING,
    RUNNING,
    DEGRADED,
    STOPPING,
    FAILED,
    RECOVERING,
    ERROR;

    /** 是否有会话在进行 / 已就绪（含降级） */
    public boolean isActive() {
        return this == PREPARING || this == STARTING || this == RUNNING
                || this == DEGRADED || this == RECOVERING;
    }

    public boolean isBusy() {
        return this == PREPARING || this == STARTING || this == STOPPING || this == RECOVERING;
    }

    /** 1.35.0（RT-002）：停止失败或状态无法确认，需要恢复 */
    public boolean isError() {
        return this == ERROR;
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
            case ERROR: return "状态异常";
            default: return name();
        }
    }
}
