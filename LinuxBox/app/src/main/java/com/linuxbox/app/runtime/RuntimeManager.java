package com.linuxbox.app.runtime;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.backend.ProotBackend;
import com.linuxbox.app.backend.RuntimeBackend;

/**
 * 1.34.0（P1 / RT-001~007）：运行时生命周期统一入口。
 *
 * 所有发行版、所有入口（首页进入桌面、转屏重建、失败恢复、切换系统前的清理）都只走这里：
 *
 *   install()   → 由 Installer 负责，RuntimeManager 只做状态前置校验
 *   start()     → 进入桌面（复用已在跑的桌面 / 按需重启旧桌面 / 全新启动）
 *   stop()      → 停止桌面会话并释放端口
 *   restart()   → 转屏重建、分辨率变更后的重启（强制收旧 X 再起）
 *   getStatus() → 状态快照（状态 + 端口 + flavor + session）
 *   checkHealth() → 健康检查（文件/进程/端口/DNS/包管理器/重复会话）
 *   recover()   → FAILED / DEGRADED 后按当前配置重试
 *
 * 1.34.0 只有 ProotBackend；VM Backend 后续按设备能力接入。
 */
public final class RuntimeManager {

    private static final Object LOCK = new Object();
    private static final RuntimeBackend BACKEND = new ProotBackend();

    private static volatile RuntimeState state = RuntimeState.STOPPED;
    private static volatile String statePhase = "";
    private static volatile String stateMessage = "";
    private static volatile String sessionId = "";
    private static volatile RuntimeManager instance;

    private RuntimeManager() {
    }

    public static RuntimeManager get(Context c) {
        if (instance == null) {
            synchronized (RuntimeManager.class) {
                if (instance == null) {
                    instance = new RuntimeManager();
                }
            }
        }
        return instance;
    }

    // ---------------------------------------------------------------- 查询

    public RuntimeState state() {
        return state;
    }

    public String sessionId() {
        return sessionId;
    }

    public RuntimeStatus getStatus(Context c) {
        return new RuntimeStatus(state, BACKEND.id(), Config.runningFlavor(),
                Config.runningFlavor().isEmpty() ? "" : Config.lastGeometry(),
                BACKEND.portOpen(), sessionId, statePhase, stateMessage);
    }

    public HealthReport checkHealth(Context c) {
        return RuntimeHealthChecker.checkAndLog(c);
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 进入桌面（RT-002）。
     *
     * 语义与 1.33.7 MainActivity.enterDesktop 完全一致：
     *   - 5901 已在监听且系统/几何都没变 → 直接复用；
     *   - 在监听但换了系统或几何变了 → 最多两轮收掉旧桌面，再全新启动；
     *   - 没在监听 → 清孤儿组件后启动，等待上限 cfg.timeoutSeconds。
     */
    public RuntimeResult start(Context c, RuntimeConfig cfg, RuntimeListener l) {
        synchronized (LOCK) {
            return startInternal(c, cfg, l, false);
        }
    }

    /**
     * 重启桌面（RT-004）：强制收掉旧 X/VNC 再按新配置启动。
     * 转屏重建、分辨率变更走这里；不会与旧会话并存，不产生重复 VNC。
     */
    public RuntimeResult restart(Context c, RuntimeConfig cfg, RuntimeListener l) {
        synchronized (LOCK) {
            long t0 = System.currentTimeMillis();
            String sid = RuntimeLog.newSessionId();
            sessionId = sid;
            RuntimeListener lsn = l == null ? RuntimeListener.NONE : l;
            setState(c, sid, RuntimeState.PREPARING, "prepare", "重启桌面 " + cfg);
            log(c, sid, "restart " + cfg);
            try {
                setState(c, sid, RuntimeState.STOPPING, "stop-old", "收掉旧桌面会话");
                for (int round = 0; round < 2 && BACKEND.portOpen(); round++) {
                    BACKEND.stopProcesses(c, false);
                    if (BACKEND.waitPort(false, 12, null)) {
                        break;
                    }
                }
                BACKEND.clearLocks(c);
                if (BACKEND.portOpen()) {
                    setState(c, sid, RuntimeState.FAILED, "stop-old", "旧桌面端口未能释放");
                    return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.STALE_GEOMETRY,
                            "stop-old", "旧桌面还在运行，端口 5901 未能释放", sid, elapsed(t0)));
                }
                setState(c, sid, RuntimeState.STARTING, "launch", "按新几何启动桌面");
                BACKEND.killOrphans(c);
                BACKEND.killStaleDesktopSessions(c);
                BACKEND.launch(c, cfg, sid, lsn);
                boolean ready = BACKEND.waitReady(c, cfg, lsn);
                if (!ready) {
                    setState(c, sid, RuntimeState.FAILED, "wait-port", "桌面服务未就绪");
                    return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.TIMEOUT,
                            "wait-port", "桌面服务在 " + cfg.timeoutSeconds + " 秒内没有响应",
                            sid, elapsed(t0)));
                }
                Config.setRunningFlavor(cfg.flavorId);
                Config.setAppliedGeometry(cfg.wantedGeometry());
                Config.savePrefs(c);
                setState(c, sid, RuntimeState.RUNNING, "ready", "桌面已就绪 " + cfg.wantedGeometry());
                log(c, sid, "restart ok in " + elapsed(t0) + "ms");
                return finish(c, lsn, sid, t0, RuntimeResult.ok(RuntimeResult.OK_STARTED,
                        "ready", "桌面已就绪", sid, elapsed(t0)));
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                setState(c, sid, RuntimeState.FAILED, "exception", m);
                log(c, sid, "restart exception: " + m);
                return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "exception", m, sid, elapsed(t0)));
            }
        }
    }

    /**
     * 停止当前桌面会话（RT-003）：收桌面进程、清 X 锁、清 runningFlavor。
     * 只等待端口释放最多约 3 秒，调用方可同步使用。
     */
    public RuntimeResult stop(Context c, RuntimeListener l) {
        return stopInternal(c, l, false);
    }

    /** 停止桌面并清掉三套系统的全部 proot 会话（切换系统 / 重装前用） */
    public RuntimeResult stopAll(Context c, RuntimeListener l) {
        return stopInternal(c, l, true);
    }

    private RuntimeResult stopInternal(Context c, RuntimeListener l, boolean allSessions) {
        synchronized (LOCK) {
            long t0 = System.currentTimeMillis();
            String sid = RuntimeLog.newSessionId();
            sessionId = sid;
            RuntimeListener lsn = l == null ? RuntimeListener.NONE : l;
            setState(c, sid, RuntimeState.STOPPING, "stop", allSessions ? "停止全部会话" : "停止桌面会话");
            log(c, sid, "stop allSessions=" + allSessions + " portOpen=" + BACKEND.portOpen());
            try {
                BACKEND.stopProcesses(c, allSessions);
                BACKEND.clearLocks(c);
                Config.setRunningFlavor("");
                Config.savePrefs(c);
                boolean closed = BACKEND.waitPort(false, 2, null);
                if (!closed) {
                    // RT-003 / RT-007：再给一次机会，只针对桌面进程，不做全量误杀
                    BACKEND.stopProcesses(c, false);
                    closed = BACKEND.waitPort(false, 1, null);
                }
                if (closed) {
                    setState(c, sid, RuntimeState.STOPPED, "stopped", "已停止，端口 5901 已释放");
                    emit(c, lsn, sid, "runtime", "✓ 桌面已停止");
                    return finish(c, lsn, sid, t0, new RuntimeResult(true, RuntimeResult.STOPPED,
                            RuntimeState.STOPPED, "stopped", "已停止", sid, elapsed(t0)));
                }
                setState(c, sid, RuntimeState.FAILED, "stop", "端口 5901 仍被占用");
                emit(c, lsn, sid, "runtime", "✗ 桌面已收进程，但端口 5901 仍被占用");
                return finish(c, lsn, sid, t0, new RuntimeResult(false, RuntimeResult.STOPPED,
                        RuntimeState.FAILED, "stop", "端口 5901 仍被占用", sid, elapsed(t0)));
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                setState(c, sid, RuntimeState.FAILED, "stop", m);
                return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "stop", m, sid, elapsed(t0)));
            }
        }
    }

    /**
     * 异常恢复（RT-007）：在 FAILED / DEGRADED / 不可用状态下，先彻底停再按当前配置重起。
     * 失败后允许调用方重试；重试不会牵连其它系统会话以外的东西（stopProcesses 只针对桌面会话）。
     */
    public RuntimeResult recover(Context c, RuntimeConfig cfg, RuntimeListener l) {
        synchronized (LOCK) {
            RuntimeListener lsn = l == null ? RuntimeListener.NONE : l;
            String sid = RuntimeLog.newSessionId();
            sessionId = sid;
            setState(c, sid, RuntimeState.RECOVERING, "recover", "异常恢复：" + stateMessage);
            RuntimeLog.write(c, sid, "runtime", "recover from state=" + state + " msg=" + stateMessage);
            return startInternal(c, cfg, lsn, true);
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private RuntimeResult startInternal(Context c, RuntimeConfig cfg, RuntimeListener l, boolean forceFresh) {
        long t0 = System.currentTimeMillis();
        String sid = RuntimeLog.newSessionId();
        sessionId = sid;
        RuntimeListener lsn = l == null ? RuntimeListener.NONE : l;
        setState(c, sid, RuntimeState.PREPARING, "prepare", "进入 " + cfg.flavorId + " · " + cfg.wantedGeometry());
        log(c, sid, "start " + cfg + " forceFresh=" + forceFresh);

        try {
            if (!BACKEND.isAvailable(c)) {
                setState(c, sid, RuntimeState.FAILED, "prepare", "proot 运行时缺失");
                return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "prepare", "proot 运行时缺失（请重新安装 App 或检查 files/linux/runtime）",
                        sid, elapsed(t0)));
            }
            if (!Config.installed(c, OsFlavor.byId(cfg.flavorId))) {
                setState(c, sid, RuntimeState.FAILED, "prepare", "目标系统未安装");
                return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "prepare", cfg.flavorId + " 尚未安装", sid, elapsed(t0)));
            }

            // 1.34.0（P2 / IN-005）：启动前轻量修复 —— 只清「确认无包管理进程」时的 pacman 残留锁 / .part
            com.linuxbox.app.installer.SystemIntegrity.repairOnRuntimeStart(c, OsFlavor.byId(cfg.flavorId), sid);

            String want = cfg.wantedGeometry();
            boolean sameFlavor = cfg.flavorId.equals(Config.runningFlavor());
            boolean geomChanged = !want.equals(Config.appliedGeometry());

            if (forceFresh || BACKEND.portOpen()) {
                boolean needStop = forceFresh || !sameFlavor || geomChanged;
                if (needStop) {
                    if (!forceFresh) {
                        String msg = geomChanged && sameFlavor
                                ? "检测到分辨率/缩放改过，重启桌面以生效…"
                                : "检测到另一个系统的桌面还在运行，先关闭…";
                        emit(c, lsn, sid, "runtime", msg);
                    }
                    setState(c, sid, RuntimeState.STOPPING, "stop-old",
                            forceFresh ? "恢复前清理旧会话" : "切换/重启桌面，收掉旧会话");
                    // 1.15.2：转屏/改分辨率后旧 X 有时退得慢，一轮 12 秒不够，最多收两轮再清锁
                    for (int round = 0; round < 2 && BACKEND.portOpen(); round++) {
                        BACKEND.stopProcesses(c, false);
                        if (BACKEND.waitPort(false, 12, null)) {
                            break;
                        }
                    }
                    BACKEND.clearLocks(c);
                }
            }

            boolean staleGeom = !forceFresh && geomChanged && BACKEND.portOpen();
            if (forceFresh || !BACKEND.portOpen()) {
                setState(c, sid, RuntimeState.STARTING, "launch", "拉起桌面会话");
                // RT-004：先清掉前几次失败可能留下的无主 start-desktop.sh 会话，
                // 避免旧会话继续占住 :1 / 5901 或往新 X 上补组件
                BACKEND.killOrphans(c);
                BACKEND.killStaleDesktopSessions(c);
                // X 锁只在端口已关闭时清：此时锁一定属于死掉的旧 X
                BACKEND.clearLocks(c);
                emit(c, lsn, sid, "runtime", "启动桌面服务…");
                BACKEND.launch(c, cfg, sid, lsn);
                boolean ready = BACKEND.waitReady(c, cfg, lsn);
                if (!ready) {
                    emit(c, lsn, sid, "runtime", "✗ 桌面服务未就绪（端口 " + Config.VNC_PORT + " 无响应）");
                    setState(c, sid, RuntimeState.FAILED, "wait-port",
                            "端口 " + Config.VNC_PORT + " 在 " + cfg.timeoutSeconds + " 秒内无响应");
                    log(c, sid, "start timeout after " + elapsed(t0) + "ms");
                    return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.TIMEOUT,
                            "wait-port", "桌面服务在 " + cfg.timeoutSeconds + " 秒内没有响应",
                            sid, elapsed(t0)));
                }
                emit(c, lsn, sid, "runtime", "✓ 桌面已就绪");
                Config.setRunningFlavor(cfg.flavorId);
                Config.setAppliedGeometry(want);
                Config.savePrefs(c);
                setState(c, sid, RuntimeState.RUNNING, "ready", "桌面已就绪 " + want);
                log(c, sid, "start ok in " + elapsed(t0) + "ms");
                return finish(c, lsn, sid, t0, RuntimeResult.ok(RuntimeResult.OK_STARTED,
                        "ready", "桌面已就绪", sid, elapsed(t0)));
            }

            if (staleGeom) {
                // 1.15.2：旧 X 还在时绝不能把新分辨率记成"已应用"
                emit(c, lsn, sid, "runtime", "✗ 旧桌面进程没能退出，分辨率仍是旧的");
                setState(c, sid, RuntimeState.FAILED, "stop-old", "旧桌面仍在运行，新几何未应用");
                log(c, sid, "stale geometry: port still open after stop attempts");
                return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.STALE_GEOMETRY,
                        "stop-old", "旧桌面进程没能退出，分辨率仍是旧的", sid, elapsed(t0)));
            }

            // 复用已在运行的桌面（同系统、同几何）
            Config.setAppliedGeometry(want);
            Config.savePrefs(c);
            setState(c, sid, RuntimeState.RUNNING, "reuse", "复用已运行的桌面 " + want);
            log(c, sid, "reuse running desktop in " + elapsed(t0) + "ms");
            return finish(c, lsn, sid, t0, RuntimeResult.ok(RuntimeResult.OK_REUSED,
                    "reuse", "复用已运行的桌面", sid, elapsed(t0)));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, sid, RuntimeState.FAILED, "exception", m);
            log(c, sid, "start exception: " + m);
            return finish(c, lsn, sid, t0, RuntimeResult.fail(RuntimeResult.EXCEPTION,
                    "exception", m, sid, elapsed(t0)));
        }
    }

    private void setState(Context c, String sid, RuntimeState s, String phase, String msg) {
        state = s;
        statePhase = phase == null ? "" : phase;
        stateMessage = msg == null ? "" : msg;
        RuntimeLog.write(c, sid, "state", s + " phase=" + statePhase + " " + stateMessage);
    }

    private void log(Context c, String sid, String msg) {
        RuntimeLog.write(c, sid, "runtime", msg);
    }

    /** 同时写统一日志和界面日志 */
    private void emit(Context c, RuntimeListener l, String sid, String tag, String msg) {
        RuntimeLog.write(c, sid, tag, msg);
        if (l != null) {
            l.onLog(msg);
        }
    }

    private RuntimeResult finish(Context c, RuntimeListener l, String sid, long t0, RuntimeResult r) {
        // 健康快照：只在成功启动（RUNNING）后 25 秒做一次 —— 端口刚通时 start-desktop.sh
        // 还在收尾（先起 dock 再 pkill/重起 xfwm4、xfdesktop），立刻查会把正常启动误报成失败。
        // 并且醒来时校验会话没被停止/替换，避免把「停止后紧接着的新启动」写成错误快照。
        if (r.ok && r.state == RuntimeState.RUNNING) {
            try {
                final Context app = c.getApplicationContext();
                final String snapSid = sid;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Thread.sleep(25000);
                            if (state == RuntimeState.RUNNING && snapSid.equals(sessionId)) {
                                RuntimeHealthChecker.checkAndLog(app);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }, "lb-health");
                t.setDaemon(true);
                t.start();
            } catch (Exception ignored) {
            }
        }
        return r;
    }

    private static long elapsed(long t0) {
        return System.currentTimeMillis() - t0;
    }

    public static String describeBackend() {
        return BACKEND.id();
    }
}
