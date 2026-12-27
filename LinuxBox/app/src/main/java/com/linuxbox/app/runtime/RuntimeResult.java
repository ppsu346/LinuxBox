package com.linuxbox.app.runtime;

/**
 * 1.34.0：生命周期动作的结果。
 *
 * 带上明确的 code，调用方据此给出原本的界面提示（文案保持 1.33.7 不变）：
 *   OK_STARTED / OK_REUSED / TIMEOUT* / STALE_GEOMETRY / STOPPED / STOP_FAILED / EXCEPTION /
 *   CANCELLED / USER_CANCELLED
 *
 * 1.35.0（RT-002）：STOPPED 仅代表「已确认进程退出」，STOP_FAILED 代表停止命令失败、
 * 端口未释放或仍有桌面/proot 残留（state=ERROR），调用方不得按「已停止」继续后续动作。
 *
 * 1.35.0（RT-003）：超时细化到三个阶段 TIMEOUT_LAUNCH / TIMEOUT_VNC / TIMEOUT_DESKTOP；
 *   TIMEOUT 保留作兼容别名。CANCELLED = 被更新的操作取代（界面忽略），
 *   USER_CANCELLED = 用户主动点「取消启动」，调用方应提示并回到首页。
 */
public final class RuntimeResult {

    public static final String OK_STARTED = "OK_STARTED";
    public static final String OK_REUSED = "OK_REUSED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String TIMEOUT_LAUNCH = "TIMEOUT_LAUNCH";
    public static final String TIMEOUT_VNC = "TIMEOUT_VNC";
    public static final String TIMEOUT_DESKTOP = "TIMEOUT_DESKTOP";
    public static final String STALE_GEOMETRY = "STALE_GEOMETRY";
    public static final String STOPPED = "STOPPED";
    public static final String STOP_FAILED = "STOP_FAILED";
    public static final String EXCEPTION = "EXCEPTION";
    public static final String CANCELLED = "CANCELLED";
    public static final String USER_CANCELLED = "USER_CANCELLED";

    public final boolean ok;
    public final String code;
    public final RuntimeState state;
    /** 失败阶段：prepare / stop-old / launch / wait-port / stop / health */
    public final String phase;
    public final String message;
    public final String sessionId;
    public final long elapsedMs;

    public RuntimeResult(boolean ok, String code, RuntimeState state, String phase,
                         String message, String sessionId, long elapsedMs) {
        this.ok = ok;
        this.code = code;
        this.state = state;
        this.phase = phase;
        this.message = message == null ? "" : message;
        this.sessionId = sessionId;
        this.elapsedMs = elapsedMs;
    }

    public static RuntimeResult ok(String code, String phase, String message, String sessionId, long elapsedMs) {
        return new RuntimeResult(true, code, RuntimeState.RUNNING, phase, message, sessionId, elapsedMs);
    }

    public static RuntimeResult fail(String code, String phase, String message, String sessionId, long elapsedMs) {
        return new RuntimeResult(false, code, RuntimeState.FAILED, phase, message, sessionId, elapsedMs);
    }

    @Override
    public String toString() {
        return "RuntimeResult{ok=" + ok + ", code=" + code + ", state=" + state
                + ", phase=" + phase + ", msg=" + message + ", session=" + sessionId
                + ", " + elapsedMs + "ms}";
    }
}
