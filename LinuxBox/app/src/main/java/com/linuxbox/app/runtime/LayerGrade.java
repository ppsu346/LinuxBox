package com.linuxbox.app.runtime;

/**
 * 1.35.0（RT-004）：单层实测结论。
 *
 * OK       —— 该层关键进程/端口/初始化均到位且无重复
 * DEGRADED —— 该层仍有部分能力，但组件缺失、重复或端口与进程不匹配
 * FAILED   —— 该层核心条件不成立（会话消失 / 无 X/VNC / 窗口管理器缺失）
 * UNKNOWN  —— ps 不可用，无法判断（不触发状态切换）
 */
public enum LayerGrade {
    OK,
    DEGRADED,
    FAILED,
    UNKNOWN;

    public String label() {
        switch (this) {
            case OK: return "正常";
            case DEGRADED: return "降级";
            case FAILED: return "异常";
            default: return "未知";
        }
    }

    public String mark() {
        switch (this) {
            case OK: return "✓";
            case DEGRADED: return "!";
            case FAILED: return "✗";
            default: return "?";
        }
    }
}
