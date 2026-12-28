package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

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
        /** 1.35.0（INS-002）：最后开始但未完成的阶段（强杀后可判断中断点） */
        public String interruptedStage = "";
        /** 1.35.0（INS-002）：Journal 记录的发行版（恢复时优先于首页选择） */
        public String journalFlavor = "";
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
        p.journalFlavor = s.flavorId;
        // 1.35.0（INS-002）：以阶段轨迹为准判断中断点，而不是只看 Journal 的当前阶段
        p.interruptedStage = InstallStageLog.interruptedStage(c, s.session);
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
        String stageName = p.interruptedStage.isEmpty() ? s.stage.label
                : InstallStage.labelOf(p.interruptedStage);
        p.summary = "上次安装（" + s.flavorId + "）在「" + stageName + "」阶段中断于 " + fmt(s.updatedAt)
                + (s.tx.isEmpty() ? "" : "，事务=" + s.tx)
                + (s.note.isEmpty() ? "" : "（" + s.note + "）")
                + "，阶段轨迹：" + InstallStageLog.describe(c, s.session);
        p.plan = planFor(c, s, target);
        return p;
    }

    /**
     * 1.35.0（INS-002）：上次安装中断时，恢复必须以 Journal 记录的发行版为准，
     * 而不是首页当前选择。正常完成 / 明确失败且无残留事务时返回 null（沿用用户选择）。
     */
    public static OsFlavor recoveryFlavor(Context c) {
        Pending p = inspect(c, null);
        if (p.journal == null || p.journalFlavor.isEmpty()) {
            return null;
        }
        // 1.35.0-r1（INS-002-01）：FAILED 且 Journal 仍保留 tx，说明 finishTx 清理失败，
        // 残留事务必须按 Journal 发行版处理，不能沿用首页当前选择。
        boolean failedWithTx = p.state == State.FAILED && !p.journal.tx.isEmpty();
        if (p.state != State.INTERRUPTED && !failedWithTx) {
            return null;
        }
        OsFlavor f = OsFlavor.byId(p.journalFlavor);
        if (f == null) {
            return null;
        }
        // 有未完成事务或确有中断阶段，才强制按 Journal 恢复
        boolean needsRecovery = !p.journal.tx.isEmpty() || !p.interruptedStage.isEmpty();
        return needsRecovery ? f : null;
    }

    /**
     * 1.35.0（INS-002）：列出「安全完成、无需重复执行」的阶段。
     * 只承认 PREPARE（proot 运行时已释放）与 DOWNLOAD（镜像完整）两类可验证产物；
     * EXTRACT / CONFIGURE / VERIFY 属于安装事务，事务未提交一律重做，绝不凭记录跳过。
     */
    public static Set<String> skippableStages(Context c, OsFlavor flavor) {
        Set<String> out = new LinkedHashSet<>();
        InstallJournal.Snapshot s = InstallJournal.read(c);
        if (s == null) {
            return out;
        }
        Set<String> done = InstallStageLog.completed(c, s.session);
        File proot = new File(Config.runtimeDir(c), "proot");
        if (done.contains(InstallStage.PREPARE.id) && proot.exists()) {
            out.add(InstallStage.PREPARE.id);
        }
        OsFlavor f = flavor != null ? flavor : OsFlavor.byId(s.flavorId);
        if (f != null && done.contains(InstallStage.DOWNLOAD.id)) {
            // 1.35.0-r1（INS-002-02）：不能只凭 95% 文件大小，必须与完成标记 + 产物校验绑定
            if (archiveComplete(f.archive(c), f.baseSize)) {
                out.add(InstallStage.DOWNLOAD.id);
            }
        }
        return out;
    }

    /** 镜像「下载/释放完成」标记文件，内容记录完成时的文件长度 */
    public static File archiveStamp(File archive) {
        return new File(archive.getAbsolutePath() + ".ok");
    }

    /** 仅在下载、内置镜像释放或导入确实正常结束后调用 */
    public static void markArchiveComplete(File archive) {
        if (archive == null || !archive.isFile() || archive.length() <= 0) {
            return;
        }
        File st = archiveStamp(archive);
        File tmp = new File(st.getAbsolutePath() + ".tmp");
        try {
            FileOutputStream f = new FileOutputStream(tmp);
            f.write((String.valueOf(archive.length()) + "\n").getBytes("UTF-8"));
            f.flush();
            f.close();
            //noinspection ResultOfMethodCallIgnored
            st.delete();
            tmp.renameTo(st);
        } catch (Exception ignored) {
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /** 标记长度与实际长度一致 + gzip 头 + 95% 下限，才算可安全复用/解压 */
    public static boolean archiveComplete(File archive, long expect) {
        if (archive == null || !archive.isFile()) {
            return false;
        }
        long len = archive.length();
        if (len <= 18 || (expect > 0 && len < expect * 95 / 100)) {
            return false;
        }
        String recorded = readSmall(archiveStamp(archive));
        if (recorded == null || !recorded.equals(String.valueOf(len))) {
            return false;
        }
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(archive);
            int a = in.read();
            int b = in.read();
            in.close();
            return a == 0x1f && b == 0x8b;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readSmall(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            in.close();
            return n > 0 ? new String(buf, 0, n, "UTF-8").trim() : null;
        } catch (Exception e) {
            return null;
        }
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
                if (f == null) {
                    // 1.35.0-r1（INS-002-03）：损坏/未知 flavor 的 Journal 不能让恢复入口抛异常
                    return "安装记录中的发行版不可识别，将按首页选择重新安装";
                }
                long have = f.archive(c).length();
                long expect = f.baseSize;
                if (archiveComplete(f.archive(c), expect)) {
                    return "镜像包已下载完成并通过校验（" + mb(have) + "），将直接使用现有镜像";
                }
                if (have > 0) {
                    return "镜像包未通过完整性校验（" + mb(have) + " / " + mb(expect) + "），将续传或重新下载";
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
            // 1.35.0（INS-002）：恢复分支只读自检，仅在排障键打开时运行
            if (sp.getBoolean("debug_ins002_selftest", false)) {
                String result = InstallRecoverySelfTest.run(c);
                RuntimeLog.write(c, null, "install", "ins002 recovery selftest " + result);
                InstallDiagnostics.info(c, "-", Config.flavorId(), "selftest",
                        "安装恢复自检 " + result);
            }
            // 1.35.0（INS-003）：适配器六项统一自检，仅在排障键打开时运行
            if (sp.getBoolean("debug_ins003_selftest", false)) {
                String result = com.linuxbox.app.distro.DistroAdapterSelfTest.run(c);
                RuntimeLog.write(c, null, "install", "ins003 adapter selftest " + result);
                InstallDiagnostics.info(c, "-", Config.flavorId(), "selftest",
                        "发行版适配器自检 " + result);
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
