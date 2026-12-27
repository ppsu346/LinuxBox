package com.linuxbox.app.runtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.backend.ProotBackend;
import com.linuxbox.app.backend.RuntimeBackend;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 运行时生命周期统一入口（1.34.0 建立，1.35.0 / RT-001 线程模型重构）。
 *
 * 所有发行版、所有入口（首页进入桌面、转屏重建、失败恢复、切换系统前的清理）都只走这里：
 *
 *   start()     → 进入桌面（复用已在跑的桌面 / 按需重启旧桌面 / 全新启动）
 *   stop()      → 停止桌面会话并释放端口
 *   restart()   → 转屏重建、分辨率变更后的重启（强制收旧 X 再起）
 *   getStatus() → 状态快照（状态 + 端口 + flavor + session）
 *   checkHealth()/checkHealthAsync() → 健康检查（文件/进程/端口/DNS/包管理器/重复会话）
 *   recover()   → FAILED / DEGRADED 后按当前配置重试
 *
 * 线程模型（1.35.0 / RT-001）：
 *   - 对外方法都是**立即返回**的异步提交，返回操作编号；真正的启动/停止/重启/健康检查
 *     只在唯一的后台线程 "lb-runtime" 上串行执行，调用方（包括 UI 线程）不会被阻塞。
 *   - 每个操作有递增的 generation（操作编号）：新操作到来时，旧操作被标记取消，
 *     旧操作的状态写入被丢弃（不会覆盖新状态）；等端口的循环会尽快退出。
 *   - 同一目标（flavor + geometry + dpi）的 start 正在执行时，重复的 start 合并到同一次操作，
 *     快速连点不会拉起多个桌面。
 *   - 所有回调（onLog / onProgress / onTick / onFinished）由主线程 Handler 派发，
 *     界面层可以直接更新 View；RuntimeManager 只持有 ApplicationContext，不持有 Activity。
 *
 * 1.34.0 只有 ProotBackend；VM Backend 后续按设备能力接入。
 */
public final class RuntimeManager {

    /** 操作结果回调（主线程） */
    public interface HealthCallback {
        void onResult(HealthReport report);
    }

    private static final Object LOCK = new Object();
    private static final RuntimeBackend BACKEND = new ProotBackend();

    /** 生命周期后台执行器：单线程，保证同一时间只有一个生命周期动作在跑 */
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "lb-runtime");
            t.setDaemon(true);
            return t;
        }
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final AtomicLong SEQ = new AtomicLong(0L);
    /** 最新一次请求的操作编号；旧操作（id != GEN）不得再写全局状态 */
    private static final AtomicLong GEN = new AtomicLong(0L);
    private static final AtomicReference<Op> CURRENT = new AtomicReference<Op>();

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

    /** 同步健康检查。可能耗时数秒（起 ps / 读状态文件），只能在后台线程调用；界面请用 checkHealthAsync */
    public HealthReport checkHealth(Context c) {
        return RuntimeHealthChecker.checkAndLog(c);
    }

    /** 1.35.0（RT-001）：健康检查也走运行时后台执行器，结果回调到主线程 */
    public void checkHealthAsync(Context c, final HealthCallback cb) {
        final Context app = c.getApplicationContext();
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final HealthReport r = RuntimeHealthChecker.checkAndLog(app);
                if (cb != null) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                cb.onResult(r);
                            } catch (Exception ignored) {
                            }
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- 生命周期（异步提交）

    /**
     * 进入桌面（RT-002）。立即返回操作编号，结果通过 listener.onFinished 在主线程回调。
     *
     * 语义与 1.33.7 MainActivity.enterDesktop 完全一致：
     *   - 5901 已在监听且系统/几何都没变 → 直接复用；
     *   - 在监听但换了系统或几何变了 → 最多两轮收掉旧桌面，再全新启动；
     *   - 没在监听 → 清孤儿组件后启动，等待上限 cfg.timeoutSeconds。
     */
    public long start(Context c, RuntimeConfig cfg, RuntimeListener l) {
        return submit(c, "start", cfg, false, l);
    }

    /** 重启桌面（RT-004）：强制收掉旧 X/VNC 再按新配置启动。转屏重建、分辨率变更走这里 */
    public long restart(Context c, RuntimeConfig cfg, RuntimeListener l) {
        return submit(c, "restart", cfg, false, l);
    }

    /** 停止当前桌面会话（RT-003）：收桌面进程、清 X 锁、清 runningFlavor */
    public long stop(Context c, RuntimeListener l) {
        return submit(c, "stop", null, false, l);
    }

    /** 停止桌面并清掉三套系统的全部 proot 会话（切换系统 / 重装前用） */
    public long stopAll(Context c, RuntimeListener l) {
        return submit(c, "stopAll", null, true, l);
    }

    /** 异常恢复（RT-007）：先彻底停再按当前配置重起；不会牵连其它系统会话 */
    public long recover(Context c, RuntimeConfig cfg, RuntimeListener l) {
        return submit(c, "recover", cfg, false, l);
    }

    /**
     * 提交一个生命周期操作。
     *
     * - 相同目标（flavor/geometry/dpi）的 start 正在排队或执行 → 合并（只加监听器，不再起一份）
     * - 否则：生成新编号并取消旧操作，旧操作的落盘状态写入会被丢弃
     */
    private long submit(Context c, String kind, RuntimeConfig cfg, boolean allSessions, RuntimeListener l) {
        final Context app = c.getApplicationContext();
        final Op op;
        synchronized (LOCK) {
            Op cur = CURRENT.get();
            // 快速连点启动：同一目标已在跑 → 复用同一次操作（只追加监听器）
            if ("start".equals(kind) && cur != null && !cur.done && !cur.cancelled.get()
                    && "start".equals(cur.kind) && cur.sameTarget(cfg)) {
                if (l != null) {
                    cur.listeners.add(l);
                }
                RuntimeLog.write(app, cur.sid, "runtime", "start coalesced into op#" + cur.id);
                return cur.id;
            }
            final long id = SEQ.incrementAndGet();
            GEN.set(id);
            if (cur != null && !cur.done) {
                cur.cancelled.set(true);
                RuntimeLog.write(app, cur.sid, "runtime",
                        "op#" + id + " (" + kind + ") supersedes op#" + cur.id);
            }
            op = new Op(id, kind, cfg, allSessions);
            if (l != null) {
                op.listeners.add(l);
            }
            CURRENT.set(op);
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    runOp(app, op);
                }
            });
        }
        return op.id;
    }

    // ---------------------------------------------------------------- 内部：操作模型

    private static final class Op {
        final long id;
        final String kind;          // start / restart / stop / stopAll / recover
        final RuntimeConfig cfg;    // stop* 为 null
        final boolean allSessions;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final CopyOnWriteArrayList<RuntimeListener> listeners = new CopyOnWriteArrayList<RuntimeListener>();
        volatile String sid = "";
        volatile boolean done = false;
        volatile RuntimeResult result;

        /** 派发器：所有回调统一切到主线程，再分发给当前关注这次操作的所有监听器 */
        final RuntimeListener fanout = new RuntimeListener() {
            @Override
            public void onLog(final String line) {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        for (RuntimeListener l : listeners) {
                            try {
                                l.onLog(line);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                });
            }

            @Override
            public void onProgress(final int percent, final String status) {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        for (RuntimeListener l : listeners) {
                            try {
                                l.onProgress(percent, status);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                });
            }

            @Override
            public void onTick(final int seconds) {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        for (RuntimeListener l : listeners) {
                            try {
                                l.onTick(seconds);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                });
            }
        };

        Op(long id, String kind, RuntimeConfig cfg, boolean allSessions) {
            this.id = id;
            this.kind = kind;
            this.cfg = cfg;
            this.allSessions = allSessions;
        }

        boolean sameTarget(RuntimeConfig other) {
            return cfg != null && other != null
                    && cfg.flavorId.equals(other.flavorId)
                    && cfg.geometry.equals(other.geometry)
                    && cfg.dpi.equals(other.dpi);
        }
    }

    private void runOp(Context c, Op op) {
        long t0 = System.currentTimeMillis();
        op.sid = RuntimeLog.newSessionId();
        if (op.cancelled.get() || op.id != GEN.get()) {
            finish(c, op, t0, cancelledResult(c, op, t0));
            return;
        }
        sessionId = op.sid;
        RuntimeResult r;
        try {
            if ("restart".equals(op.kind)) {
                r = restartInternal(c, op);
            } else if ("stop".equals(op.kind) || "stopAll".equals(op.kind)) {
                r = stopInternal(c, op);
            } else if ("recover".equals(op.kind)) {
                r = recoverInternal(c, op);
            } else {
                r = startInternal(c, op, false);
            }
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, op, RuntimeState.FAILED, "exception", m);
            RuntimeLog.write(c, op.sid, "runtime", op.kind + " exception: " + m);
            r = RuntimeResult.fail(RuntimeResult.EXCEPTION, "exception", m, op.sid, elapsed(t0));
        }
        finish(c, op, t0, r);
    }

    /** 操作结束：落结果 → 释放引用 → 主线程回调监听器；成功启动的 25 秒后补一次健康快照 */
    private void finish(Context c, final Op op, long t0, final RuntimeResult r) {
        op.result = r;
        op.done = true;
        CURRENT.compareAndSet(op, null);
        // 健康快照：只在成功启动（RUNNING）后 25 秒做一次 —— 端口刚通时 start-desktop.sh
        // 还在收尾（先起 dock 再 pkill/重起 xfwm4、xfdesktop），立刻查会把正常启动误报成失败。
        // 并且醒来时校验会话没被停止/替换，避免把「停止后紧接着的新启动」写成错误快照。
        if (r.ok && r.state == RuntimeState.RUNNING) {
            final Context app = c.getApplicationContext();
            final String snapSid = op.sid;
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (state == RuntimeState.RUNNING && snapSid.equals(sessionId)) {
                        EXEC.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    RuntimeHealthChecker.checkAndLog(app);
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    }
                }
            }, 25000);
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                for (RuntimeListener l : op.listeners) {
                    try {
                        l.onFinished(r);
                    } catch (Exception ignored) {
                    }
                }
                op.listeners.clear();
            }
        });
    }

    // ---------------------------------------------------------------- 内部：各操作实现（都在 lb-runtime 线程）

    private RuntimeResult startInternal(Context c, Op op, boolean forceFresh) {
        long t0 = System.currentTimeMillis();
        RuntimeConfig cfg = op.cfg;
        RuntimeListener lsn = op.fanout;
        setState(c, op, RuntimeState.PREPARING, "prepare",
                "进入 " + cfg.flavorId + " · " + cfg.wantedGeometry());
        log(c, op, "start " + cfg + " forceFresh=" + forceFresh + " op#" + op.id);

        try {
            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }
            if (!BACKEND.isAvailable(c)) {
                setState(c, op, RuntimeState.FAILED, "prepare", "proot 运行时缺失");
                return RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "prepare", "proot 运行时缺失（请重新安装 App 或检查 files/linux/runtime）",
                        op.sid, elapsed(t0));
            }
            if (!Config.installed(c, OsFlavor.byId(cfg.flavorId))) {
                setState(c, op, RuntimeState.FAILED, "prepare", "目标系统未安装");
                return RuntimeResult.fail(RuntimeResult.EXCEPTION,
                        "prepare", cfg.flavorId + " 尚未安装", op.sid, elapsed(t0));
            }

            // 1.34.0（P2 / IN-005）：启动前轻量修复 —— 只清「确认无包管理进程」时的 pacman 残留锁 / .part
            com.linuxbox.app.installer.SystemIntegrity.repairOnRuntimeStart(c, OsFlavor.byId(cfg.flavorId), op.sid);
            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }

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
                        emit(c, op, "runtime", msg);
                    }
                    setState(c, op, RuntimeState.STOPPING, "stop-old",
                            forceFresh ? "恢复前清理旧会话" : "切换/重启桌面，收掉旧会话");
                    // 1.15.2：转屏/改分辨率后旧 X 有时退得慢，一轮 12 秒不够，最多收两轮再清锁
                    for (int round = 0; round < 2 && BACKEND.portOpen(); round++) {
                        if (isCancelled(op)) {
                            return cancelledResult(c, op, t0);
                        }
                        BACKEND.stopProcesses(c, false);
                        if (BACKEND.waitPort(false, 12, null, op.cancelled)) {
                            break;
                        }
                    }
                    if (isCancelled(op)) {
                        return cancelledResult(c, op, t0);
                    }
                    BACKEND.clearLocks(c);
                }
            }

            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }

            boolean staleGeom = !forceFresh && geomChanged && BACKEND.portOpen();
            if (forceFresh || !BACKEND.portOpen()) {
                setState(c, op, RuntimeState.STARTING, "launch", "拉起桌面会话");
                // RT-004：先清掉前几次失败可能留下的无主 start-desktop.sh 会话，
                // 避免旧会话继续占住 :1 / 5901 或往新 X 上补组件
                BACKEND.killOrphans(c);
                BACKEND.killStaleDesktopSessions(c);
                // X 锁只在端口已关闭时清：此时锁一定属于死掉的旧 X
                BACKEND.clearLocks(c);
                if (isCancelled(op)) {
                    return cancelledResult(c, op, t0);
                }
                emit(c, op, "runtime", "启动桌面服务…");
                BACKEND.launch(c, cfg, op.sid, lsn);
                boolean ready = BACKEND.waitReady(c, cfg, lsn, op.cancelled);
                if (!ready && isCancelled(op)) {
                    // 被新操作取代：把刚拉起的子进程收干净（RT-001：取消不留残留 VNC）
                    cleanupCancelledLaunch(c);
                    return cancelledResult(c, op, t0);
                }
                if (!ready) {
                    emit(c, op, "runtime", "✗ 桌面服务未就绪（端口 " + Config.VNC_PORT + " 无响应）");
                    setState(c, op, RuntimeState.FAILED, "wait-port",
                            "端口 " + Config.VNC_PORT + " 在 " + cfg.timeoutSeconds + " 秒内无响应");
                    log(c, op, "start timeout after " + elapsed(t0) + "ms");
                    return RuntimeResult.fail(RuntimeResult.TIMEOUT,
                            "wait-port", "桌面服务在 " + cfg.timeoutSeconds + " 秒内没有响应",
                            op.sid, elapsed(t0));
                }
                if (isCancelled(op)) {
                    cleanupCancelledLaunch(c);
                    return cancelledResult(c, op, t0);
                }
                emit(c, op, "runtime", "✓ 桌面已就绪");
                Config.setRunningFlavor(cfg.flavorId);
                Config.setAppliedGeometry(want);
                Config.savePrefs(c);
                setState(c, op, RuntimeState.RUNNING, "ready", "桌面已就绪 " + want);
                log(c, op, "start ok in " + elapsed(t0) + "ms");
                return RuntimeResult.ok(RuntimeResult.OK_STARTED,
                        "ready", "桌面已就绪", op.sid, elapsed(t0));
            }

            if (staleGeom) {
                // 1.15.2：旧 X 还在时绝不能把新分辨率记成"已应用"
                emit(c, op, "runtime", "✗ 旧桌面进程没能退出，分辨率仍是旧的");
                setState(c, op, RuntimeState.FAILED, "stop-old", "旧桌面仍在运行，新几何未应用");
                log(c, op, "stale geometry: port still open after stop attempts");
                return RuntimeResult.fail(RuntimeResult.STALE_GEOMETRY,
                        "stop-old", "旧桌面进程没能退出，分辨率仍是旧的", op.sid, elapsed(t0));
            }

            // 复用已在运行的桌面（同系统、同几何）
            Config.setAppliedGeometry(want);
            Config.savePrefs(c);
            setState(c, op, RuntimeState.RUNNING, "reuse", "复用已运行的桌面 " + want);
            log(c, op, "reuse running desktop in " + elapsed(t0) + "ms");
            return RuntimeResult.ok(RuntimeResult.OK_REUSED,
                    "reuse", "复用已运行的桌面", op.sid, elapsed(t0));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, op, RuntimeState.FAILED, "exception", m);
            log(c, op, "start exception: " + m);
            return RuntimeResult.fail(RuntimeResult.EXCEPTION, "exception", m, op.sid, elapsed(t0));
        }
    }

    private RuntimeResult restartInternal(Context c, Op op) {
        long t0 = System.currentTimeMillis();
        RuntimeConfig cfg = op.cfg;
        RuntimeListener lsn = op.fanout;
        setState(c, op, RuntimeState.PREPARING, "prepare", "重启桌面 " + cfg);
        log(c, op, "restart " + cfg + " op#" + op.id);
        try {
            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }
            setState(c, op, RuntimeState.STOPPING, "stop-old", "收掉旧桌面会话");
            for (int round = 0; round < 2 && BACKEND.portOpen(); round++) {
                if (isCancelled(op)) {
                    return cancelledResult(c, op, t0);
                }
                BACKEND.stopProcesses(c, false);
                if (BACKEND.waitPort(false, 12, null, op.cancelled)) {
                    break;
                }
            }
            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }
            BACKEND.clearLocks(c);
            if (BACKEND.portOpen()) {
                setState(c, op, RuntimeState.FAILED, "stop-old", "旧桌面端口未能释放");
                return RuntimeResult.fail(RuntimeResult.STALE_GEOMETRY,
                        "stop-old", "旧桌面还在运行，端口 5901 未能释放", op.sid, elapsed(t0));
            }
            setState(c, op, RuntimeState.STARTING, "launch", "按新几何启动桌面");
            BACKEND.killOrphans(c);
            BACKEND.killStaleDesktopSessions(c);
            if (isCancelled(op)) {
                return cancelledResult(c, op, t0);
            }
            BACKEND.launch(c, cfg, op.sid, lsn);
            boolean ready = BACKEND.waitReady(c, cfg, lsn, op.cancelled);
            if (!ready && isCancelled(op)) {
                cleanupCancelledLaunch(c);
                return cancelledResult(c, op, t0);
            }
            if (!ready) {
                setState(c, op, RuntimeState.FAILED, "wait-port", "桌面服务未就绪");
                return RuntimeResult.fail(RuntimeResult.TIMEOUT,
                        "wait-port", "桌面服务在 " + cfg.timeoutSeconds + " 秒内没有响应",
                        op.sid, elapsed(t0));
            }
            if (isCancelled(op)) {
                cleanupCancelledLaunch(c);
                return cancelledResult(c, op, t0);
            }
            Config.setRunningFlavor(cfg.flavorId);
            Config.setAppliedGeometry(cfg.wantedGeometry());
            Config.savePrefs(c);
            setState(c, op, RuntimeState.RUNNING, "ready", "桌面已就绪 " + cfg.wantedGeometry());
            log(c, op, "restart ok in " + elapsed(t0) + "ms");
            return RuntimeResult.ok(RuntimeResult.OK_STARTED,
                    "ready", "桌面已就绪", op.sid, elapsed(t0));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, op, RuntimeState.FAILED, "exception", m);
            log(c, op, "restart exception: " + m);
            return RuntimeResult.fail(RuntimeResult.EXCEPTION, "exception", m, op.sid, elapsed(t0));
        }
    }

    private RuntimeResult stopInternal(Context c, Op op) {
        long t0 = System.currentTimeMillis();
        boolean allSessions = op.allSessions;
        setState(c, op, RuntimeState.STOPPING, "stop", allSessions ? "停止全部会话" : "停止桌面会话");
        log(c, op, "stop allSessions=" + allSessions + " portOpen=" + BACKEND.portOpen() + " op#" + op.id);
        try {
            BACKEND.stopProcesses(c, allSessions);
            BACKEND.clearLocks(c);
            if (isCurrent(op)) {
                Config.setRunningFlavor("");
                Config.savePrefs(c);
            }
            boolean closed = BACKEND.waitPort(false, 2, null, op.cancelled);
            if (!closed && !isCancelled(op)) {
                // RT-003 / RT-007：再给一次机会，只针对桌面进程，不做全量误杀
                BACKEND.stopProcesses(c, false);
                closed = BACKEND.waitPort(false, 1, null, op.cancelled);
            }
            if (isCancelled(op)) {
                // 已被更新的操作取代：状态由新操作接管，这里不再写 STOPPED / FAILED
                return cancelledResult(c, op, t0);
            }
            if (closed) {
                setState(c, op, RuntimeState.STOPPED, "stopped", "已停止，端口 5901 已释放");
                emit(c, op, "runtime", "✓ 桌面已停止");
                return new RuntimeResult(true, RuntimeResult.STOPPED,
                        RuntimeState.STOPPED, "stopped", "已停止", op.sid, elapsed(t0));
            }
            setState(c, op, RuntimeState.FAILED, "stop", "端口 5901 仍被占用");
            emit(c, op, "runtime", "✗ 桌面已收进程，但端口 5901 仍被占用");
            return new RuntimeResult(false, RuntimeResult.STOPPED,
                    RuntimeState.FAILED, "stop", "端口 5901 仍被占用", op.sid, elapsed(t0));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, op, RuntimeState.FAILED, "stop", m);
            return RuntimeResult.fail(RuntimeResult.EXCEPTION, "stop", m, op.sid, elapsed(t0));
        }
    }

    private RuntimeResult recoverInternal(Context c, Op op) {
        setState(c, op, RuntimeState.RECOVERING, "recover", "异常恢复：" + stateMessage);
        RuntimeLog.write(c, op.sid, "runtime", "recover from state=" + state + " msg=" + stateMessage);
        return startInternal(c, op, true);
    }

    // ---------------------------------------------------------------- 内部：状态 / 日志 / 辅助

    private static boolean isCancelled(Op op) {
        return op.cancelled.get() || op.id != GEN.get();
    }

    private static boolean isCurrent(Op op) {
        return op.id == GEN.get();
    }

    /** 取消启动时清掉已拉起的子进程，避免残留 VNC / 桌面组件（RT-001） */
    private static void cleanupCancelledLaunch(Context c) {
        try {
            if (BACKEND.portOpen()) {
                BACKEND.stopProcesses(c, false);
                BACKEND.waitPort(false, 5, null, null);
            }
        } catch (Exception ignored) {
        }
    }

    private RuntimeResult cancelledResult(Context c, Op op, long t0) {
        RuntimeLog.write(c, op.sid, "runtime",
                op.kind + " cancelled (superseded by op#" + GEN.get() + ") after " + elapsed(t0) + "ms");
        return new RuntimeResult(false, RuntimeResult.CANCELLED, RuntimeState.STOPPED, "cancelled",
                "已被新的操作取代", op.sid, elapsed(t0));
    }

    /** 1.35.0（RT-001）：只有最新操作能写全局状态；旧操作只记日志 */
    private void setState(Context c, Op op, RuntimeState s, String phase, String msg) {
        String ph = phase == null ? "" : phase;
        String m = msg == null ? "" : msg;
        boolean current = isCurrent(op);
        if (current) {
            state = s;
            statePhase = ph;
            stateMessage = m;
        }
        RuntimeLog.write(c, op.sid, "state", (current ? "" : "stale ") + s + " phase=" + ph + " " + m);
    }

    private void log(Context c, Op op, String msg) {
        RuntimeLog.write(c, op.sid, "runtime", msg);
    }

    /** 同时写统一日志和界面日志（经主线程派发） */
    private void emit(Context c, Op op, String tag, String msg) {
        RuntimeLog.write(c, op.sid, tag, msg);
        op.fanout.onLog(msg);
    }

    private static long elapsed(long t0) {
        return System.currentTimeMillis() - t0;
    }

    public static String describeBackend() {
        return BACKEND.id();
    }
}
