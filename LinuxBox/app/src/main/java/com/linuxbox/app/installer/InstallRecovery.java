package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 1.34.0（P2 / IN-003、IN-006）：安装中断识别与安全恢复。
 *
 * 两条路径：
 *   1. 冷启动 / 回到首页时 {@link #onAppStart(Context)}：只读状态文件，未收尾就把「上次停在哪」
 *      写进 runtime.log（不改界面 —— 1.34.0 要求界面保持不变）。
 *   2. 用户再次点安装时 {@link #describePending(Context, OsFlavor)}：把恢复策略说清楚，
 *      让 Installer 在日志里明确告诉用户是续传、复用镜像还是重新解压。
 *
 * 恢复原则：不猜、不删用户数据。
 *   - 镜像包在下载阶段被打断：保留已下载部分，交给下载器断点续传（HttpDownloader 走 Range）。
 *   - 解压/配置/自检阶段被打断：rootfs 必然不完整，下次安装会先清理再重解压（prepareRootfsDir 负责）。
 *   - 只有状态记录本身会被覆盖，rootfs 与下载目录不会在「识别」阶段被触碰。
 */
public final class InstallRecovery {

    public enum State {
        /** 没有安装记录 */
        NONE,
        /** 上一次安装正常结束（DONE） */
        DONE,
        /** 上一次安装明确失败（FAILED） */
        FAILED,
        /** 上一次安装被打断（未收尾） */
        INTERRUPTED
    }

    public static final class Pending {
        public State state = State.NONE;
        public InstallJournal.Snapshot journal;
        /** 一句话说明当前状态（日志用） */
        public String summary = "";
        /** 建议的恢复策略（日志用） */
        public String plan = "";
    }

    private InstallRecovery() {
    }

    /** 读取状态并给出摘要与恢复策略 */
    public static Pending inspect(Context c, OsFlavor target) {
        Pending p = new Pending();
        InstallJournal.Snapshot s = InstallJournal.read(c);
        p.journal = s;
        if (s == null || s.stage == null) {
            p.state = State.NONE;
            return p;
        }
        if (s.stage == InstallStage.DONE) {
            p.state = State.DONE;
            p.summary = "上次安装（" + s.flavorId + "）正常完成于 " + fmt(s.updatedAt);
            return p;
        }
        if (s.stage == InstallStage.FAILED) {
            p.state = State.FAILED;
            p.summary = "上次安装（" + s.flavorId + "）失败于 " + fmt(s.updatedAt)
                    + (s.tx.isEmpty() ? "" : "，事务=" + s.tx)
                    + (s.note.isEmpty() ? "" : "：" + s.note);
            p.plan = planFor(c, s, target);
            return p;
        }
        p.state = State.INTERRUPTED;
        p.summary = "上次安装（" + s.flavorId + "）在「" + s.stage.label + "」阶段中断于 " + fmt(s.updatedAt)
                + (s.tx.isEmpty() ? "" : "，事务=" + s.tx)
                + (s.note.isEmpty() ? "" : "（" + s.note + "）");
        p.plan = planFor(c, s, target);
        return p;
    }

    /** 根据中断阶段给出恢复策略（纯文本，写日志用） */
    private static String planFor(Context c, InstallJournal.Snapshot s, OsFlavor target) {
        String base = planForStage(c, s, target);
        if (s.tx.isEmpty()) {
            return base;
        }
        return base + "；先按 Journal 清理未完成事务 " + s.tx
                + "，并以 Journal 记录的发行版（" + s.flavorId + "）为准恢复";
    }

    private static String planForStage(Context c, InstallJournal.Snapshot s, OsFlavor target) {
        if (s.stage == null) {
            return "将重新开始安装";
        }
        switch (s.stage) {
            case PREPARE:
                return "将重新开始安装（proot 运行时保留，无需重新释放）";
            case DOWNLOAD: {
                OsFlavor f = target != null ? target : OsFlavor.byId(s.flavorId);
                long have = f.archive(c).length();
                long expect = f.baseSize;
                if (expect > 0 && have >= expect * 95 / 100) {
                    return "镜像包已基本下载完成（" + mb(have) + "），将直接使用现有镜像";
                }
                if (have > 0) {
                    return "镜像包已下载部分（" + mb(have) + " / " + mb(expect) + "），将尝试断点续传";
                }
                return "将重新下载镜像";
            }
            case EXTRACT:
                return "rootfs 尚未解压完整，将清理残留后重新解压";
            case CONFIGURE:
            case VERIFY:
                return "rootfs 已解压但未完成配置/自检，将重新解压并配置";
            default:
                return "将重新开始安装";
        }
    }

    /**
     * 应用启动时调用：如果上次安装被打断，写一条统一日志。
     * 不改界面、不改文件（除日志外无副作用）。
     */
    public static void onAppStart(Context c) {
        try {
            Pending p = inspect(c, null);
            if (p.state == State.INTERRUPTED) {
                RuntimeLog.write(c, p.journal.session, "install", "detected interrupted install: " + p.summary);
                RuntimeLog.write(c, p.journal.session, "install", "recovery plan: " + p.plan);
            }
        } catch (Exception ignored) {
        }
        try {
            android.content.SharedPreferences sp = c.getSharedPreferences("linuxbox", android.content.Context.MODE_PRIVATE);
            boolean wantSelfTest = sp.getBoolean("debug_ins001_selftest", false);
            RuntimeLog.write(c, null, "install", "onAppStart selftest=" + wantSelfTest);
            if (wantSelfTest) {
                RootfsTransaction.selfTest(c);
            }
        } catch (Exception e) {
            RuntimeLog.write(c, null, "install", "onAppStart selftest exception: "
                    + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private static String mb(long bytes) {
        if (bytes <= 0) {
            return "0 MB";
        }
        if (bytes < 1024 * 1024) {
            return (bytes / 1024) + " KB";
        }
        return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private static String fmt(long ms) {
        if (ms <= 0) {
            return "未知时间";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(ms));
    }
}
