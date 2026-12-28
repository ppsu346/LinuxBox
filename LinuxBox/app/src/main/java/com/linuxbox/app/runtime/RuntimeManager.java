package com.linuxbox.app.runtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.backend.LaunchProbe;
import com.linuxbox.app.backend.ProotBackend;
import com.linuxbox.app.backend.RuntimeBackend;
import com.linuxbox.app.backend.StopProbe;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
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
 * 1.35.0 / RT-002（停止失败状态一致性）：
 *   - stop / stopAll 必须在「停止命令成功 + 端口关闭 + 实际活进程复检干净」后才置 STOPPED；
 *     否则置 ERROR、保留 Config.runningFlavor()、写 files/linux/logs/stop-diagnostics.txt。
 *   - recover() 与 ERROR 状态下的 start() 都会先重新检查实际进程并彻底清理，
 *     确认干净后才继续，避免残留 proot / VNC 与新会话冲突。
 *
 * 1.35.0 / RT-003（分阶段超时与用户取消）：
 *   - 启动分三段独立计时：launch（proot 会话拉起）→ vnc（5901 可连）→ desktop（XFCE/Dock/顶栏加载），
 *     每段超时写 files/linux/logs/start-diagnostics.txt（含阶段、阈值、进程现场与容器日志尾），
 *     并清理已拉起的子进程，避免残留抢占 :1 / 5901。
 *   - cancelCurrent() 支持用户主动取消启动/重建/恢复；清理已创建子进程后才置 STOPPED 并回 USER_CANCELLED；
 *     清理不干净则走 RT-002 的 ERROR + 诊断路径。
 *   - 旧操作（op.id != GEN）绝不写全局状态；新操作到来时旧操作在当前 lb-runtime 线程上先清理完
 *     子进程，才轮到新操作 launch，杜绝「旧任务在新任务之后改状态或误杀新会话」。
 *
 * 1.35.0 / RT-004（运行状态与实际系统状态同步）：
 *   - 健康检查产出 Runtime（proot 会话 + Linux 初始化）/ Display（X/VNC + 5901）/
 *     Desktop（XFCE / Dock / 顶栏）三层实测结论（{@link RuntimeLayers}），写入 health.txt
 *     与 getStatus()，不再仅凭 VNC 端口开放判定完整桌面正常。
 *   - 启动/复用完成即按三层结论落 RUNNING 或 DEGRADED；运行期间每 15 秒心跳同步一次
 *     （Activity onResume 也触发），连续 2 次确认后才切换状态，避免启动收尾/看门狗抖动误判。
 *   - 会话与显示同时消失 → 同步为 STOPPED；任一组件异常/降级 → DEGRADED；恢复齐全 → RUNNING。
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
    /** 1.35.0（RT-004）：最近一次三层实测快照 */
    private static volatile RuntimeLayers layers = RuntimeLayers.unknown();
    /** 心跳同步与防抖（只在 lb-runtime / MAIN 上访问） */
    private static final AtomicLong SYNC_GEN = new AtomicLong(0L);
    private static final int SYNC_INTERVAL_MS = 15000;
    private static final int SYNC_DEBOUNCE = 2;
    private static int mismatchStreak = 0;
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

    /** 1.35.0（RT-004）：最近一次 Runtime / Display / Desktop 三层实测快照 */
    public RuntimeLayers layers() {
        return layers;
    }

    public RuntimeStatus getStatus(Context c) {
        return new RuntimeStatus(state, BACKEND.id(), Config.runningFlavor(),
                Config.runningFlavor().isEmpty() ? "" : Config.lastGeometry(),
                BACKEND.portOpen(), sessionId, statePhase, stateMessage, layers);
    }

    /** 同步健康检查。可能耗时数秒（起 ps / 读状态文件），只能在后台线程调用；界面请用 checkHealthAsync */
    public HealthReport checkHealth(Context c) {
        HealthReport r = RuntimeHealthChecker.checkAndLog(c);
        layers = r.layers;
        return r;
    }

    /** 1.35.0（RT-001）：健康检查也走运行时后台执行器，结果回调到主线程 */
    public void checkHealthAsync(Context c, final HealthCallback cb) {
        final Context app = c.getApplicationContext();
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final HealthReport r = RuntimeHealthChecker.checkAndLog(app);
                layers = r.layers;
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

    /**
     * 1.35.0（RT-004）：按实际三层状态同步全局运行状态（不阻塞调用方）。
     * 供 Activity onResume / 诊断入口主动触发；后台还有 15 秒心跳持续同步。
     * 有生命周期操作进行中时跳过；连续 2 次实测一致才切换状态，防抖动。
     */
    public void syncStatusAsync(Context c) {
        syncStatusAsync(c, null);
    }

    /** 同上，额外把三层健康报告回调到主线程 */
    public void syncStatusAsync(Context c, final HealthCallback cb) {
        final Context app = c.getApplicationContext();
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final HealthReport r = syncFromActual(app, sessionId);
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
     * 1.35.0（RT-003）：用户主动取消正在执行的启动 / 转屏重建 / 恢复任务。
     *
     * 立即返回（不阻塞 UI），只标记取消；子进程清理在 lb-runtime 上串行完成，
     * 通过原 listener.onFinished 回调 USER_CANCELLED（清理失败则 STOP_FAILED / ERROR）。
     * 不接受取消 stop / stopAll，避免留下半停状态。
     *
     * @return true = 确有正在执行/排队的可取消启动任务被标记取消
     */
    public boolean cancelCurrent(Context c) {
        synchronized (LOCK) {
            Op cur = CURRENT.get();
            if (cur == null || cur.done || cur.cancelled.get()) {
                return false;
            }
            if (!"start".equals(cur.kind) && !"restart".equals(cur.kind) && !"recover".equals(cur.kind)) {
                return false;
            }
            cur.userCancelled.set(true);
            cur.cancelled.set(true);
            RuntimeLog.write(c == null ? null : c.getApplicationContext(), cur.sid, "runtime",
                    "user cancel requested op#" + cur.id + " (" + cur.kind + ") stage=" + cur.stage);
            return true;
        }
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
        /** RT-003：区分「用户主动取消」与「被更新的操作取代」 */
        final AtomicBoolean userCancelled = new AtomicBoolean(false);
        final CopyOnWriteArrayList<RuntimeListener> listeners = new CopyOnWriteArrayList<RuntimeListener>();
        volatile String sid = "";
        /** RT-003：当前所处阶段（prepare / launch / vnc / desktop / stop-old ...） */
        volatile String stage = "";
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
            // 排队期间用户就点了取消：仍走清理并回 USER_CANCELLED，不让界面卡在"启动中"
            finish(c, op, t0, op.userCancelled.get() && isCurrent(op)
                    ? userCancel(c, op, t0) : cancelledResult(c, op, t0));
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
            if ("stop".equals(op.kind) || "stopAll".equals(op.kind)) {
                stopFailure(c, op, t0, false, null, Config.runningFlavor(), "停止过程异常：" + m);
                r = new RuntimeResult(false, RuntimeResult.STOP_FAILED, RuntimeState.ERROR,
                        "stop", m, op.sid, elapsed(t0));
            } else {
                setState(c, op, RuntimeState.FAILED, "exception", m);
                RuntimeLog.write(c, op.sid, "runtime", op.kind + " exception: " + m);
                r = RuntimeResult.fail(RuntimeResult.EXCEPTION, "exception", m, op.sid, elapsed(t0));
            }
        }
        finish(c, op, t0, r);
    }

    /** 操作结束：落结果 → 释放引用 → 主线程回调监听器；成功启动的 25 秒后补一次健康快照 */
    private void finish(Context c, final Op op, long t0, final RuntimeResult r) {
        // 1.35.0-r1（RT-001-01）：已过期操作绝不派发成功结果，避免旧操作让 UI 进入桌面
        final RuntimeResult result;
        if (!isCurrent(op) && r.ok) {
            result = new RuntimeResult(false, RuntimeResult.CANCELLED, state, "cancelled",
                    "已被新的操作取代", op.sid, elapsed(t0));
            RuntimeLog.write(c, op.sid, "runtime",
                    "op#" + op.id + " success downgraded to CANCELLED (superseded by op#" + GEN.get() + ")");
        } else {
            result = r;
        }
        op.result = result;
        op.done = true;
        CURRENT.compareAndSet(op, null);
        // 1.35.0（RT-004）：成功启动（RUNNING / DEGRADED）后启动三层状态同步心跳。
        // 首次仍在 25 秒后进行 —— 端口刚通时 start-desktop.sh 还在收尾
        // （先起 dock 再 pkill/重起 xfwm4、xfdesktop），立刻查会把正常启动误判成降级。
        if (result.ok && (result.state == RuntimeState.RUNNING || result.state == RuntimeState.DEGRADED)) {
            scheduleSyncLoop(c.getApplicationContext(), op.id);
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                for (RuntimeListener l : op.listeners) {
                    try {
                        l.onFinished(result);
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
        // 先取入口状态：下面 setState(PREPARING) 会覆盖 ERROR，
        // 必须先记下「是否从上一次停止失败恢复」（RT-002）
        final boolean fromError = (state == RuntimeState.ERROR);
        setState(c, op, RuntimeState.PREPARING, "prepare",
                "进入 " + cfg.flavorId + " · " + cfg.wantedGeometry());
        log(c, op, "start " + cfg + " forceFresh=" + forceFresh + " op#" + op.id);

        try {
            if (isCancelled(op)) {
                return handleCancel(c, op, t0);
            }
            // 1.35.0（RT-002）：上次停止失败留下 ERROR 时，启动前重新检查并清理实际残留，
            // 不能只看 5901 端口就复用旧桌面，也不能带着残留进程直接 launch
            if (fromError) {
                StopProbe pre = BACKEND.probeStopState(c, false);
                log(c, op, "start from ERROR pre-probe " + pre.toText());
                if (!pre.clean()) {
                    setState(c, op, RuntimeState.RECOVERING, "recover-before-start", "启动前清理上次停止残留");
                    for (int round = 1; round <= 3; round++) {
                        if (isCancelled(op)) {
                            return handleCancel(c, op, t0);
                        }
                        BACKEND.stopProcesses(c, false);
                        BACKEND.killOrphans(c);
                        BACKEND.killStaleDesktopSessions(c);
                        BACKEND.waitPort(false, 2, null, op.cancelled);
                        if (isCancelled(op)) {
                            return handleCancel(c, op, t0);
                        }
                        StopProbe p = BACKEND.probeStopState(c, false);
                        log(c, op, "start cleanup round#" + round + " " + p.toText());
                        if (p.clean()) {
                            BACKEND.clearLocks(c);
                            break;
                        }
                        if (round == 3) {
                            return stopFailure(c, op, t0, false, p, Config.runningFlavor(),
                                    "启动前清理残留失败，无法安全启动");
                        }
                    }
                } else {
                    BACKEND.clearLocks(c);
                    Config.setRunningFlavor("");
                    Config.savePrefs(c);
                }
                setState(c, op, RuntimeState.PREPARING, "prepare",
                        "进入 " + cfg.flavorId + " · " + cfg.wantedGeometry());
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
                return handleCancel(c, op, t0);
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
                            return handleCancel(c, op, t0);
                        }
                        BACKEND.stopProcesses(c, false);
                        if (BACKEND.waitPort(false, 12, null, op.cancelled)) {
                            break;
                        }
                    }
                    if (isCancelled(op)) {
                        return handleCancel(c, op, t0);
                    }
                    BACKEND.clearLocks(c);
                }
            }

            if (isCancelled(op)) {
                return handleCancel(c, op, t0);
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
                    return handleCancel(c, op, t0);
                }
                emit(c, op, "runtime", "启动桌面服务…");
                BACKEND.launch(c, cfg, op.sid, lsn);
                op.stage = "launch";
                if (!waitLaunch(c, op, cfg.launchTimeoutSeconds)) {
                    if (isCancelled(op)) {
                        return handleCancel(c, op, t0);
                    }
                    LaunchProbe p = BACKEND.probeLaunchState(c);
                    return startTimeout(c, op, t0, "launch", RuntimeResult.TIMEOUT_LAUNCH,
                            "proot 桌面会话在 " + cfg.launchTimeoutSeconds + " 秒内未拉起（" + p.toText() + "）", p);
                }
                op.stage = "vnc";
                if (!waitVnc(c, op, cfg.vncTimeoutSeconds)) {
                    if (isCancelled(op)) {
                        return handleCancel(c, op, t0);
                    }
                    LaunchProbe p = BACKEND.probeLaunchState(c);
                    return startTimeout(c, op, t0, "vnc", RuntimeResult.TIMEOUT_VNC,
                            "VNC 端口 " + Config.VNC_PORT + " 在 " + cfg.vncTimeoutSeconds
                                    + " 秒内无响应（" + p.toText() + "）", p);
                }
                op.stage = "desktop";
                if (!waitDesktop(c, op, cfg.desktopTimeoutSeconds)) {
                    if (isCancelled(op)) {
                        return handleCancel(c, op, t0);
                    }
                    LaunchProbe p = BACKEND.probeLaunchState(c);
                    String miss = p.missing();
                    return startTimeout(c, op, t0, "desktop", RuntimeResult.TIMEOUT_DESKTOP,
                            "桌面组件在 " + cfg.desktopTimeoutSeconds + " 秒内未加载完成"
                                    + (miss.isEmpty() ? "" : "：" + miss), p);
                }
                if (isCancelled(op)) {
                    return handleCancel(c, op, t0);
                }
                op.stage = "ready";
                emit(c, op, "runtime", "✓ 桌面已就绪");
                // 1.35.0-r1（RT-001-01）：代次检查 + 全局状态/Config 写入在同一临界区
                synchronized (LOCK) {
                    if (!isCurrent(op)) {
                        return cancelledResult(c, op, t0);
                    }
                    Config.setRunningFlavor(cfg.flavorId);
                    Config.setAppliedGeometry(want);
                    Config.savePrefs(c);
                }
                // 1.35.0（RT-004）：启动结果按 Runtime / Display / Desktop 三层实测落状态
                RuntimeLayers readyLayers = RuntimeHealthChecker.check(c, OsFlavor.byId(cfg.flavorId)).layers;
                layers = readyLayers;
                RuntimeState readyState = readyLayers.allOk()
                        ? RuntimeState.RUNNING : RuntimeState.DEGRADED;
                setState(c, op, readyState, "ready", readyLayers.allOk()
                        ? ("桌面已就绪 " + want)
                        : ("桌面已就绪但状态降级：" + readyLayers.summary()));
                log(c, op, "start ok in " + elapsed(t0) + "ms layers=" + readyLayers.summary());
                return new RuntimeResult(true, RuntimeResult.OK_STARTED, readyState, "ready",
                        readyLayers.allOk() ? "桌面已就绪" : "桌面已就绪（降级）", op.sid, elapsed(t0));
            }

            if (staleGeom) {
                // 1.15.2：旧 X 还在时绝不能把新分辨率记成"已应用"
                // 1.35.0（RT-002）：停止旧桌面失败按 ERROR 处理并落诊断，不清 runningFlavor
                StopProbe probe = BACKEND.probeStopState(c, false);
                writeStopDiagnostics(c, op, t0, true, probe, Config.runningFlavor(),
                        "旧桌面进程没能退出，分辨率仍是旧的");
                emit(c, op, "runtime", "✗ 旧桌面进程没能退出，分辨率仍是旧的");
                setState(c, op, RuntimeState.ERROR, "stop-old", "旧桌面仍在运行，新几何未应用");
                log(c, op, "stale geometry: port still open after stop attempts");
                return new RuntimeResult(false, RuntimeResult.STALE_GEOMETRY, RuntimeState.ERROR,
                        "stop-old", "旧桌面进程没能退出，分辨率仍是旧的", op.sid, elapsed(t0));
            }

            // 复用已在运行的桌面（同系统、同几何）前，必须复检实际进程与三层状态：
            // 不能仅凭 5901 可连就判 RUNNING（RT-002 / RT-004）
            StopProbe reuseProbe = BACKEND.probeStopState(c, false);
            RuntimeLayers reuseLayers = RuntimeHealthChecker.check(c, OsFlavor.byId(cfg.flavorId)).layers;
            layers = reuseLayers;
            log(c, op, "reuse pre-probe " + reuseProbe.toText() + " layers=" + reuseLayers.summary());
            if (!sameFlavor || reuseProbe.desktopResidual <= 0
                    || reuseLayers.runtime == LayerGrade.FAILED
                    || reuseLayers.display == LayerGrade.FAILED) {
                String why = !sameFlavor
                        ? "端口 5901 仍在监听，但运行的是 " + Config.runningFlavor() + " 而非 " + cfg.flavorId
                        : "端口 5901 可连但 " + reuseLayers.summary() + "，无法确认完整桌面";
                writeStopDiagnostics(c, op, t0, true, reuseProbe, Config.runningFlavor(), why);
                setState(c, op, RuntimeState.ERROR, "reuse-check", why + "，无法确认运行环境");
                return new RuntimeResult(false, RuntimeResult.STOP_FAILED, RuntimeState.ERROR,
                        "reuse-check", why + "，请先清理残留再试", op.sid, elapsed(t0));
            }

            // 复用已在运行的桌面（同系统、同几何）；桌面组件不全时只报 DEGRADED，不假报 RUNNING
            RuntimeState reuseState = reuseLayers.allOk() ? RuntimeState.RUNNING : RuntimeState.DEGRADED;
            Config.setAppliedGeometry(want);
            Config.savePrefs(c);
            setState(c, op, reuseState, "reuse", reuseLayers.allOk()
                    ? ("复用已运行的桌面 " + want)
                    : ("复用桌面但状态降级：" + reuseLayers.summary()));
            log(c, op, "reuse running desktop in " + elapsed(t0) + "ms layers=" + reuseLayers.summary());
            return new RuntimeResult(true, RuntimeResult.OK_REUSED, reuseState, "reuse",
                    reuseLayers.allOk() ? "复用已运行的桌面" : "复用已运行的桌面（降级）",
                    op.sid, elapsed(t0));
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
                return handleCancel(c, op, t0);
            }
            setState(c, op, RuntimeState.STOPPING, "stop-old", "收掉旧桌面会话");
            for (int round = 0; round < 2 && BACKEND.portOpen(); round++) {
                if (isCancelled(op)) {
                    return handleCancel(c, op, t0);
                }
                BACKEND.stopProcesses(c, false);
                if (BACKEND.waitPort(false, 12, null, op.cancelled)) {
                    break;
                }
            }
            if (isCancelled(op)) {
                return handleCancel(c, op, t0);
            }
            BACKEND.clearLocks(c);
            if (BACKEND.portOpen()) {
                StopProbe probe = BACKEND.probeStopState(c, false);
                writeStopDiagnostics(c, op, t0, true, probe, Config.runningFlavor(),
                        "重建前旧桌面端口未能释放");
                setState(c, op, RuntimeState.ERROR, "stop-old", "旧桌面端口未能释放");
                return new RuntimeResult(false, RuntimeResult.STALE_GEOMETRY, RuntimeState.ERROR,
                        "stop-old", "旧桌面还在运行，端口 5901 未能释放", op.sid, elapsed(t0));
            }
            setState(c, op, RuntimeState.STARTING, "launch", "按新几何启动桌面");
            BACKEND.killOrphans(c);
            BACKEND.killStaleDesktopSessions(c);
            if (isCancelled(op)) {
                return handleCancel(c, op, t0);
            }
            BACKEND.launch(c, cfg, op.sid, lsn);
            op.stage = "launch";
            if (!waitLaunch(c, op, cfg.launchTimeoutSeconds)) {
                if (isCancelled(op)) {
                    return handleCancel(c, op, t0);
                }
                LaunchProbe p = BACKEND.probeLaunchState(c);
                return startTimeout(c, op, t0, "launch", RuntimeResult.TIMEOUT_LAUNCH,
                        "proot 桌面会话在 " + cfg.launchTimeoutSeconds + " 秒内未拉起（" + p.toText() + "）", p);
            }
            op.stage = "vnc";
            if (!waitVnc(c, op, cfg.vncTimeoutSeconds)) {
                if (isCancelled(op)) {
                    return handleCancel(c, op, t0);
                }
                LaunchProbe p = BACKEND.probeLaunchState(c);
                return startTimeout(c, op, t0, "vnc", RuntimeResult.TIMEOUT_VNC,
                        "VNC 端口 " + Config.VNC_PORT + " 在 " + cfg.vncTimeoutSeconds
                                + " 秒内无响应（" + p.toText() + "）", p);
            }
            op.stage = "desktop";
            if (!waitDesktop(c, op, cfg.desktopTimeoutSeconds)) {
                if (isCancelled(op)) {
                    return handleCancel(c, op, t0);
                }
                LaunchProbe p = BACKEND.probeLaunchState(c);
                String miss = p.missing();
                return startTimeout(c, op, t0, "desktop", RuntimeResult.TIMEOUT_DESKTOP,
                        "桌面组件在 " + cfg.desktopTimeoutSeconds + " 秒内未加载完成"
                                + (miss.isEmpty() ? "" : "：" + miss), p);
            }
            if (isCancelled(op)) {
                return handleCancel(c, op, t0);
            }
            op.stage = "ready";
            // 1.35.0-r1（RT-001-01）：代次检查 + 全局状态/Config 写入在同一临界区
            synchronized (LOCK) {
                if (!isCurrent(op)) {
                    return cancelledResult(c, op, t0);
                }
                Config.setRunningFlavor(cfg.flavorId);
                Config.setAppliedGeometry(cfg.wantedGeometry());
                Config.savePrefs(c);
            }
            RuntimeLayers readyLayers = RuntimeHealthChecker.check(c, OsFlavor.byId(cfg.flavorId)).layers;
            layers = readyLayers;
            RuntimeState readyState = readyLayers.allOk()
                    ? RuntimeState.RUNNING : RuntimeState.DEGRADED;
            setState(c, op, readyState, "ready", readyLayers.allOk()
                    ? ("桌面已就绪 " + cfg.wantedGeometry())
                    : ("桌面已就绪但状态降级：" + readyLayers.summary()));
            log(c, op, "restart ok in " + elapsed(t0) + "ms layers=" + readyLayers.summary());
            return new RuntimeResult(true, RuntimeResult.OK_STARTED, readyState, "ready",
                    readyLayers.allOk() ? "桌面已就绪" : "桌面已就绪（降级）", op.sid, elapsed(t0));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            setState(c, op, RuntimeState.FAILED, "exception", m);
            log(c, op, "restart exception: " + m);
            return RuntimeResult.fail(RuntimeResult.EXCEPTION, "exception", m, op.sid, elapsed(t0));
        }
    }

    /**
     * 1.35.0（RT-002）：停止会话。
     *
     * 判定顺序：停止命令执行成功 → 5901 关闭 → 实际活进程复检干净（StopProbe）。
     * 只有三项都满足才置 STOPPED 并清 runningFlavor / X 锁；否则置 ERROR、
     * 保留 runningFlavor 并落诊断文件，避免"假停止"导致下次启动与残留进程冲突。
     */
    private RuntimeResult stopInternal(Context c, Op op) {
        long t0 = System.currentTimeMillis();
        boolean allSessions = op.allSessions;
        String flavorBefore = Config.runningFlavor();
        setState(c, op, RuntimeState.STOPPING, "stop", allSessions ? "停止全部会话" : "停止桌面会话");
        log(c, op, "stop allSessions=" + allSessions + " portOpen=" + BACKEND.portOpen()
                + " runningFlavor=" + (flavorBefore.isEmpty() ? "-" : flavorBefore) + " op#" + op.id);
        boolean cmdOk = true;
        StopProbe probe = null;
        try {
            for (int round = 1; round <= 3; round++) {
                if (isCancelled(op)) {
                    return cancelledResult(c, op, t0);
                }
                boolean ok = BACKEND.stopProcesses(c, allSessions);
                cmdOk = cmdOk && ok;
                if (round >= 2) {
                    // 第二轮起加清无主桌面组件与残留 start-desktop.sh 会话
                    BACKEND.killOrphans(c);
                    BACKEND.killStaleDesktopSessions(c);
                }
                BACKEND.waitPort(false, round == 3 ? 1 : 2, null, op.cancelled);
                if (isCancelled(op)) {
                    return cancelledResult(c, op, t0);
                }
                probe = BACKEND.probeStopState(c, allSessions);
                log(c, op, "stop round#" + round + " cmdOk=" + ok + " " + probe.toText());
                if (probe.clean()) {
                    break;
                }
            }
            if (isCancelled(op)) {
                // 已被更新的操作取代：状态由新操作接管，这里不再写 STOPPED / ERROR
                return cancelledResult(c, op, t0);
            }
            if (probe != null && probe.clean()) {
                BACKEND.clearLocks(c);
                if (isCurrent(op)) {
                    Config.setRunningFlavor("");
                    Config.savePrefs(c);
                }
                setState(c, op, RuntimeState.STOPPED, "stopped", "已停止，端口 5901 已释放且无残留进程");
                emit(c, op, "runtime", "✓ 桌面已停止");
                return new RuntimeResult(true, RuntimeResult.STOPPED,
                        RuntimeState.STOPPED, "stopped", "已停止", op.sid, elapsed(t0));
            }
            return stopFailure(c, op, t0, cmdOk, probe, flavorBefore,
                    "端口 5901 或桌面/proot 进程仍有残留");
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return stopFailure(c, op, t0, false, probe, flavorBefore,
                    "停止过程异常：" + m + "（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 1.35.0（RT-002）：停止失败或状态无法确认 —— ERROR + 保留 runningFlavor + 落诊断 */
    private RuntimeResult stopFailure(Context c, Op op, long t0, boolean cmdOk,
                                      StopProbe probe, String flavorBefore, String reason) {
        String detail = probe == null ? "probe=unavailable" : probe.toText();
        String msg = reason + "（" + detail + "）";
        setState(c, op, RuntimeState.ERROR, "stop-incomplete", msg);
        writeStopDiagnostics(c, op, t0, cmdOk, probe, flavorBefore, reason);
        emit(c, op, "runtime", "✗ " + reason + "（诊断已保存至 stop-diagnostics.txt）");
        return new RuntimeResult(false, RuntimeResult.STOP_FAILED, RuntimeState.ERROR,
                "stop", msg, op.sid, elapsed(t0));
    }

    /** 1.35.0-r1（RT-003-01）：恢复被取消时收敛终态：清理复检通过→STOPPED，否则→ERROR */
    private RuntimeResult recoverCancel(Context c, Op op, long t0, String flavorBefore) {
        if (!isCurrent(op)) {
            return cancelledResult(c, op, t0);
        }
        StopProbe probe = cleanupCancelledLaunch(c);
        if (probe != null && probe.clean()) {
            BACKEND.clearLocks(c);
            Config.setRunningFlavor("");
            Config.savePrefs(c);
            setState(c, op, RuntimeState.STOPPED, "cancelled", "恢复已取消，清理复检通过");
            return new RuntimeResult(false, RuntimeResult.USER_CANCELLED, RuntimeState.STOPPED,
                    "cancelled", "已取消恢复并清理桌面进程", op.sid, elapsed(t0));
        }
        return stopFailure(c, op, t0, false, probe, flavorBefore, "取消恢复后清理复检未通过");
    }

    /**
     * 1.35.0（RT-002）：异常恢复 —— 先重新检查实际进程状态并彻底清理所有会话，
     * 确认干净后才按当前配置重新启动；清理不干净则停在 ERROR，绝不盲目 launch。
     */
    private RuntimeResult recoverInternal(Context c, Op op) {
        long t0 = System.currentTimeMillis();
        setState(c, op, RuntimeState.RECOVERING, "recover", "异常恢复：" + stateMessage);
        RuntimeLog.write(c, op.sid, "runtime", "recover from state=" + state + " msg=" + stateMessage);
        StopProbe before = BACKEND.probeStopState(c, true);
        log(c, op, "recover pre-probe " + before.toText());
        String flavorBefore = Config.runningFlavor();
        for (int round = 1; round <= 3; round++) {
            if (isCancelled(op)) {
                // 1.35.0-r1（RT-003-01）：恢复取消必须收敛到 STOPPED 或 ERROR，不能停在 RECOVERING
                return recoverCancel(c, op, t0, flavorBefore);
            }
            BACKEND.stopProcesses(c, true);
            BACKEND.killOrphans(c);
            BACKEND.killStaleDesktopSessions(c);
            BACKEND.waitPort(false, 2, null, op.cancelled);
            if (isCancelled(op)) {
                return recoverCancel(c, op, t0, flavorBefore);
            }
            StopProbe p = BACKEND.probeStopState(c, true);
            log(c, op, "recover cleanup round#" + round + " " + p.toText());
            if (p.clean()) {
                BACKEND.clearLocks(c);
                if (isCurrent(op)) {
                    Config.setRunningFlavor("");
                    Config.savePrefs(c);
                }
                return startInternal(c, op, true);
            }
            if (round == 3) {
                return stopFailure(c, op, t0, false, p, flavorBefore,
                        "恢复前清理失败，无法确认运行环境");
            }
        }
        return stopFailure(c, op, t0, false, before, flavorBefore, "恢复前检查失败");
    }

    // ---------------------------------------------------------------- 内部：RT-003 分阶段等待

    private static void sleep1s() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 阶段 1：确认 proot 桌面会话进程已拉起（不是只等 launch() 调用返回） */
    private boolean waitLaunch(Context c, Op op, int seconds) {
        int limit = Math.max(1, seconds);
        log(c, op, "stage launch timeout=" + limit + "s");
        for (int i = 0; i < limit; i++) {
            if (isCancelled(op)) {
                return false;
            }
            if (BACKEND.portOpen()) {
                return true;
            }
            LaunchProbe p = BACKEND.probeLaunchState(c);
            if (p.launched()) {
                log(c, op, "launch detected at " + (i + 1) + "s " + p.toText());
                return true;
            }
            RuntimeListener l = op.fanout;
            if (l != null) {
                if (i % 5 == 0) {
                    l.onProgress(6 + Math.min(12, i / 2), "拉起桌面会话 " + (i + 1) + "s/" + limit + "s");
                }
                l.onTick(i);
            }
            sleep1s();
        }
        return false;
    }

    /** 阶段 2：等待 VNC 5901 端口可连 */
    private boolean waitVnc(Context c, Op op, int seconds) {
        int limit = Math.max(1, seconds);
        log(c, op, "stage vnc timeout=" + limit + "s");
        for (int i = 0; i < limit; i++) {
            if (isCancelled(op)) {
                return false;
            }
            if (BACKEND.portOpen()) {
                return true;
            }
            RuntimeListener l = op.fanout;
            if (l != null) {
                if (i % 5 == 0) {
                    l.onProgress(18 + Math.min(62, i * 62 / limit),
                            "等待 VNC 就绪 " + (i + 1) + "s/" + limit + "s");
                }
                l.onTick(i);
            }
            sleep1s();
        }
        return BACKEND.portOpen();
    }

    /** 阶段 3：端口通后等待 XFCE / Dock / 顶栏组件加载完成 */
    private boolean waitDesktop(Context c, Op op, int seconds) {
        int limit = Math.max(1, seconds);
        log(c, op, "stage desktop timeout=" + limit + "s");
        for (int i = 0; i < limit; i++) {
            if (isCancelled(op)) {
                return false;
            }
            if (!BACKEND.portOpen()) {
                log(c, op, "desktop stage: VNC port closed at " + (i + 1) + "s");
                return false;
            }
            LaunchProbe p = BACKEND.probeLaunchState(c);
            if (p.desktopReady()) {
                log(c, op, "desktop ready at " + (i + 1) + "s " + p.toText());
                return true;
            }
            RuntimeListener l = op.fanout;
            if (l != null) {
                if (i % 5 == 0) {
                    l.onProgress(80 + Math.min(16, i * 16 / limit),
                            "桌面加载中 " + (i + 1) + "s/" + limit + "s");
                }
                l.onTick(i);
            }
            sleep1s();
        }
        return false;
    }

    /** RT-003：阶段超时 —— 诊断落盘 + FAILED + 清理子进程（不干净则升级为 ERROR） */
    private RuntimeResult startTimeout(Context c, Op op, long t0, String stage, String code,
                                       String reason, LaunchProbe probe) {
        writeStartDiagnostics(c, op, t0, code, stage, reason, probe);
        if (!isCurrent(op)) {
            return cancelledResult(c, op, t0);
        }
        emit(c, op, "runtime", "✗ " + reason + "（诊断已保存至 start-diagnostics.txt）");
        setState(c, op, RuntimeState.FAILED, stage, reason);
        log(c, op, code + " stage=" + stage + " after " + elapsed(t0) + "ms");
        StopProbe after = cleanupCancelledLaunch(c);
        if (!after.clean()) {
            return stopFailure(c, op, t0, false, after, Config.runningFlavor(),
                    code + " 后的残留清理未完成");
        }
        return RuntimeResult.fail(code, stage, reason, op.sid, elapsed(t0));
    }

    /** RT-003：区分「用户主动取消」与「被新操作取代」 */
    private RuntimeResult handleCancel(Context c, Op op, long t0) {
        if (op.userCancelled.get() && isCurrent(op)) {
            return userCancel(c, op, t0);
        }
        cleanupCancelledLaunch(c);
        return cancelledResult(c, op, t0);
    }

    /** RT-003：用户取消 —— 清理已创建的子进程并复检干净后才置 STOPPED */
    private RuntimeResult userCancel(Context c, Op op, long t0) {
        emit(c, op, "runtime", "正在取消启动，清理已创建的子进程…");
        StopProbe probe = cleanupCancelledLaunch(c);
        if (probe != null && probe.clean()) {
            BACKEND.clearLocks(c);
            Config.setRunningFlavor("");
            Config.savePrefs(c);
            setState(c, op, RuntimeState.STOPPED, "cancelled", "已取消启动并清理桌面进程");
            writeStartDiagnostics(c, op, t0, RuntimeResult.USER_CANCELLED, op.stage,
                    "用户取消，已清理子进程", null);
            emit(c, op, "runtime", "✓ 已取消启动，端口 5901 已释放且无残留进程");
            return new RuntimeResult(false, RuntimeResult.USER_CANCELLED, RuntimeState.STOPPED,
                    "cancelled", "已取消启动并清理桌面进程", op.sid, elapsed(t0));
        }
        writeStartDiagnostics(c, op, t0, RuntimeResult.USER_CANCELLED, op.stage,
                "用户取消，但残留清理失败", null);
        return stopFailure(c, op, t0, false, probe, Config.runningFlavor(),
                "取消启动后仍有残留进程");
    }

    // ---------------------------------------------------------------- 内部：状态 / 日志 / 辅助

    /**
     * 1.35.0（RT-004）：启动成功后编排三层状态心跳。
     * 首次在 25 秒后执行（避开 start-desktop.sh 收尾重启 xfwm4 的窗口），之后每 15 秒一次；
     * 每次启动生成新 token，旧循环自动退出，不会并存多个心跳。
     */
    private static void scheduleSyncLoop(final Context c, final long opId) {
        final long myGen = SYNC_GEN.incrementAndGet();
        mismatchStreak = 0;
        // 排障/真机验收钩子：SharedPreferences("linuxbox").debug_sync_interval_ms（1000~60000，默认 15000）
        final int interval = Math.max(1000, Math.min(60000,
                c.getSharedPreferences("linuxbox", android.content.Context.MODE_PRIVATE)
                        .getInt("debug_sync_interval_ms", SYNC_INTERVAL_MS)));
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (myGen != SYNC_GEN.get() || opId != GEN.get()) {
                    mismatchStreak = 0;
                    return;
                }
                RuntimeState s = state;
                if (s != RuntimeState.RUNNING && s != RuntimeState.DEGRADED) {
                    mismatchStreak = 0;
                    return;
                }
                EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            syncFromActual(c, sessionId);
                        } catch (Exception ignored) {
                        }
                    }
                });
                MAIN.postDelayed(this, interval);
            }
        }, 25000);
    }

    /**
     * 1.35.0（RT-004）：在 lb-runtime 上做一次三层实测并同步全局状态。
     * 连续 2 次目标状态一致才切换，避免进程瞬时抖动造成状态来回跳变。
     */
    private static HealthReport syncFromActual(Context c, String sid) {
        HealthReport report = RuntimeHealthChecker.checkAndLog(c);
        RuntimeLayers fresh = report.layers;
        // 1.35.0-r1（RT-001-01）：状态推导与提交全部在 LOCK 内，并在提交前复查代次
        synchronized (LOCK) {
        layers = fresh;
        Op cur = CURRENT.get();
        if (cur != null && !cur.done) {
            mismatchStreak = 0;
            return report;
        }
        RuntimeState s = state;
        if (s != RuntimeState.RUNNING && s != RuntimeState.DEGRADED) {
            mismatchStreak = 0;
            return report;
        }
        RuntimeState target = fresh.impliedState();
        if (target == null || target == s) {
            mismatchStreak = 0;
            return report;
        }
        mismatchStreak++;
        if (mismatchStreak < SYNC_DEBOUNCE) {
            RuntimeLog.write(c, sid, "layer-sync", "pending " + s + "->" + target
                    + " streak=" + mismatchStreak + "/" + SYNC_DEBOUNCE + " " + fresh.summary());
            return report;
        }
        mismatchStreak = 0;
        String before = s + " phase=" + statePhase;
        if (target == RuntimeState.STOPPED) {
            Config.setRunningFlavor("");
            Config.savePrefs(c);
            BACKEND.clearLocks(c);
        }
        state = target;
        statePhase = "layer-sync";
        stateMessage = "与实际状态同步：" + fresh.summary();
        RuntimeLog.write(c, sid, "layer-sync", before + " -> " + target
                + " reason=" + fresh.summary() + " | " + fresh.toText().replace('\n', ' '));
        RuntimeLog.writeReport(c, "layer-sync.txt",
                "time=" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                        + " session=" + sid + "\n"
                        + "before=" + before + " after=" + target + "\n"
                        + "layers=" + fresh.summary() + "\n"
                        + fresh.toText() + "\n"
                        + "state=" + target + " phase=layer-sync msg=" + stateMessage + "\n\n"
                        + report.toText());
        }
        return report;
    }

    private static boolean isCancelled(Op op) {
        return op.cancelled.get() || op.id != GEN.get();
    }

    private static boolean isCurrent(Op op) {
        return op.id == GEN.get();
    }

    /**
     * RT-001 / RT-003：取消或超时后清掉已拉起的子进程，并用 StopProbe 复检。
     * 在 lb-runtime 单线程上先于后续新操作执行完毕，不会误杀新会话。
     */
    private static StopProbe cleanupCancelledLaunch(Context c) {
        StopProbe p = null;
        try {
            for (int round = 1; round <= 3; round++) {
                BACKEND.stopProcesses(c, false);
                BACKEND.killOrphans(c);
                BACKEND.killStaleDesktopSessions(c);
                BACKEND.waitPort(false, round == 3 ? 1 : 2, null, null);
                p = BACKEND.probeStopState(c, false);
                RuntimeLog.write(c, null, "cancel", "cleanup round#" + round + " " + p.toText());
                if (p.clean()) {
                    return p;
                }
            }
        } catch (Exception e) {
            RuntimeLog.write(c, null, "cancel", "cleanup exception: " + e.getMessage());
        }
        return p == null
                ? new StopProbe(false, BACKEND.portOpen(), -1, -1, false, "probe unavailable")
                : p;
    }

    /** 1.35.0（RT-003）：启动阶段超时 / 用户取消诊断落盘（含配置、阈值、进程现场与容器日志尾） */
    private static void writeStartDiagnostics(Context c, Op op, long t0, String code,
                                              String stage, String reason, LaunchProbe probe) {
        StringBuilder sb = new StringBuilder();
        sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append(" session=").append(op.sid)
                .append(" op#").append(op.id).append(" (").append(op.kind).append(")\n");
        sb.append("result=").append(code).append(" stage=").append(stage)
                .append(" reason=").append(reason).append('\n');
        if (op.cfg != null) {
            sb.append("config=").append(op.cfg).append('\n');
        }
        sb.append("elapsedMs=").append(elapsed(t0))
                .append(" port5901=").append(BACKEND.portOpen() ? "OPEN" : "CLOSED")
                .append(" runningFlavor=")
                .append(Config.runningFlavor().isEmpty() ? "-" : Config.runningFlavor()).append('\n');
        sb.append("launchProbe=").append(probe == null ? "n/a" : probe.toText()).append('\n');
        if (probe != null && !probe.details.isEmpty()) {
            sb.append("processes:\n").append(probe.details).append('\n');
        }
        try {
            OsFlavor f = op.cfg == null ? null : OsFlavor.byId(op.cfg.flavorId);
            File rootfs = Config.rootfsDir(c, f == null ? Config.flavor() : f);
            String[] logs = {"tmp/vnc.log", "tmp/xstart.log", "tmp/xfwm4.log", "tmp/xfce4-panel.log"};
            for (String log : logs) {
                String tail = com.linuxbox.app.diagnostics.LogCenter.tail(new File(rootfs, log), 12);
                if (!tail.isEmpty()) {
                    sb.append("--- ").append(log).append(" ---\n").append(tail);
                }
            }
        } catch (Exception ignored) {
        }
        String appTail = com.linuxbox.app.diagnostics.LogCenter.tail(
                new File(RuntimeLog.logsDir(c), "desktop.log"), 20);
        if (!appTail.isEmpty()) {
            sb.append("--- desktop.log ---\n").append(appTail);
        }
        String text = sb.toString();
        if (isCurrent(op)) {
            RuntimeLog.writeReport(c, "start-diagnostics.txt", text);
        }
        RuntimeLog.write(c, op.sid, "start-diag", (isCurrent(op) ? "" : "stale ") + code
                + " stage=" + stage + " " + reason + " " + elapsed(t0) + "ms");
    }

    private RuntimeResult cancelledResult(Context c, Op op, long t0) {
        RuntimeLog.write(c, op.sid, "runtime",
                op.kind + " cancelled (superseded by op#" + GEN.get() + ") after " + elapsed(t0) + "ms");
        return new RuntimeResult(false, RuntimeResult.CANCELLED, state, "cancelled",
                "已被新的操作取代", op.sid, elapsed(t0));
    }

    /** 1.35.0（RT-002）：停止失败/残留诊断落盘，保留现场供用户与日志中心排查 */
    private static void writeStopDiagnostics(Context c, Op op, long t0, boolean cmdOk,
                                             StopProbe probe, String flavorBefore, String reason) {
        StringBuilder sb = new StringBuilder();
        sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append(" session=").append(op.sid)
                .append(" op#").append(op.id).append(" (").append(op.kind).append(")\n");
        sb.append("result=ERROR reason=").append(reason).append('\n');
        sb.append("cmdOk=").append(cmdOk)
                .append(" runningFlavor=").append(flavorBefore.isEmpty() ? "-" : flavorBefore)
                .append(" elapsedMs=").append(elapsed(t0)).append('\n');
        sb.append(probe == null ? "probe=unavailable\n" : "probe=" + probe.toText() + '\n');
        sb.append("hint=残留进程会与新桌面争用 :1 / 5901，请点「清理并恢复」或在终端检查进程。\n");
        String text = sb.toString();
        RuntimeLog.writeReport(c, "stop-diagnostics.txt", text);
        RuntimeLog.write(c, op.sid, "stop-diag", text.replace('\n', ' ').trim());
    }

    /** 1.35.0（RT-001）：只有最新操作能写全局状态；旧操作只记日志 */
    private void setState(Context c, Op op, RuntimeState s, String phase, String msg) {
        String ph = phase == null ? "" : phase;
        String m = msg == null ? "" : msg;
        boolean current;
        // 1.35.0-r1（RT-001-01）：代次检查与状态写入必须与 submit() 用同一把锁
        synchronized (LOCK) {
            current = isCurrent(op);
            if (current) {
                state = s;
                statePhase = ph;
                stateMessage = m;
                mismatchStreak = 0;
            }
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
