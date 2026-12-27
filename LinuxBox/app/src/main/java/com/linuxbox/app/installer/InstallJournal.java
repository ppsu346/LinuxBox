package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;

/**
 * 1.34.0（P2 / IN-001、IN-003）：安装进度日志（落盘），用于识别「上次安装中断」。
 *
 * 位置：files/linux/install.state（纯文本 key=value，原子写：先写 .tmp 再改名）。
 * 字段：
 *   stage       当前阶段（InstallStage.id）
 *   flavor      目标系统 id
 *   session     安装会话号（与 runtime.log 的 session 格式一致）
 *   startedAt   安装开始时间（epoch ms）
 *   updatedAt   最近一次更新时间
 *   archiveBytes / archiveExpect  镜像包当前大小 / 期望大小
 *   tx          未收尾的安装事务目录名（1.35.0 / INS-001，空表示无事务）
 *   note        最近一次阶段说明（不含换行）
 *
 * 约束：只在 App 侧读写，不依赖 proot；任何异常都吞掉，不能因为写状态失败影响安装主流程。
 */
public final class InstallJournal {

    /** 一条状态快照，字段都可能为 null / 0 */
    public static final class Snapshot {
        public InstallStage stage;
        public String flavorId = "";
        public String session = "";
        public long startedAt;
        public long updatedAt;
        public long archiveBytes;
        public long archiveExpect;
        public String tx = "";
        public String note = "";

        /** 是否是「未收尾」的安装（被打断、或崩溃前没来得及写 DONE/FAILED） */
        public boolean unfinished() {
            return stage != null && !stage.finished();
        }
    }

    private InstallJournal() {
    }

    public static File file(Context c) {
        return new File(Config.baseDir(c), "install.state");
    }

    // ---------------------------------------------------------------- 写

    public static synchronized void begin(Context c, OsFlavor flavor) {
        Snapshot s = new Snapshot();
        s.stage = InstallStage.PREPARE;
        s.flavorId = flavor.id;
        s.session = RuntimeLog.newSessionId();
        s.startedAt = System.currentTimeMillis();
        s.updatedAt = s.startedAt;
        s.tx = "";
        s.note = "开始安装 " + flavor.title();
        write(c, s);
        // 1.35.0（INS-002 / INS-005）：新会话重置阶段轨迹与诊断报告
        InstallStageLog.clear(c);
        InstallStageLog.begin(c, s.session, InstallStage.PREPARE, s.note);
        InstallDiagnostics.reset(c, s.session, flavor.id);
        InstallDiagnostics.stageStart(c, s.session, flavor.id, InstallStage.PREPARE.id);
    }

    /** 1.35.0（INS-001）：记录 / 清除当前安装事务目录名，便于失败后按 Journal 恢复 */
    public static synchronized void tx(Context c, String txName) {
        Snapshot s = read(c);
        if (s == null) {
            return;
        }
        s.tx = txName == null ? "" : clean(txName);
        s.updatedAt = System.currentTimeMillis();
        write(c, s);
    }

    /**
     * 1.35.0（INS-002）：切换阶段时先把上一阶段记为「安全完成（rc=0）」，
     * 再登记新阶段开始；阶段轨迹与统一诊断同步落盘。
     */
    public static synchronized void stage(Context c, InstallStage stage, String note) {
        Snapshot s = read(c);
        if (s == null) {
            s = new Snapshot();
            s.flavorId = Config.flavorId();
            s.session = RuntimeLog.newSessionId();
            s.startedAt = System.currentTimeMillis();
        }
        boolean changed = s.stage != stage;
        if (changed && s.stage != null) {
            InstallStageLog.done(c, s.session, s.stage, 0, "阶段完成：" + s.stage.label);
            InstallDiagnostics.stageDone(c, s.session, s.flavorId, s.stage.id, 0,
                    stageElapsed(c, s.session, s.stage.id), "阶段完成：" + s.stage.label);
        }
        s.stage = stage;
        s.updatedAt = System.currentTimeMillis();
        s.note = clean(note);
        write(c, s);
        if (changed) {
            InstallStageLog.begin(c, s.session, stage, note);
            InstallDiagnostics.stageStart(c, s.session, s.flavorId, stage.id);
        }
    }

    /** 1.35.0（INS-002）：阶段以非零退出码结束（失败），保留原始 rc */
    public static synchronized void stageFailed(Context c, int rc, String note) {
        Snapshot s = read(c);
        if (s == null || s.stage == null) {
            return;
        }
        InstallStageLog.done(c, s.session, s.stage, rc == 0 ? 1 : rc, note);
        InstallDiagnostics.stageDone(c, s.session, s.flavorId, s.stage.id,
                rc == 0 ? 1 : rc, stageElapsed(c, s.session, s.stage.id), note);
        s.updatedAt = System.currentTimeMillis();
        s.note = clean(note);
        write(c, s);
    }

    public static synchronized void archive(Context c, long bytes, long expect) {
        Snapshot s = read(c);
        if (s == null) {
            return;
        }
        s.archiveBytes = bytes;
        s.archiveExpect = expect;
        s.updatedAt = System.currentTimeMillis();
        write(c, s);
    }

    public static synchronized void finish(Context c, boolean ok, String note) {
        Snapshot s = read(c);
        if (s == null) {
            s = new Snapshot();
            s.flavorId = Config.flavorId();
            s.session = RuntimeLog.newSessionId();
            s.startedAt = System.currentTimeMillis();
        }
        InstallStage previous = s.stage;
        s.stage = ok ? InstallStage.DONE : InstallStage.FAILED;
        if (ok) {
            s.tx = "";
        }
        long elapsed = previous == null ? 0 : stageElapsed(c, s.session, previous.id);
        s.updatedAt = System.currentTimeMillis();
        s.note = clean(note);
        write(c, s);
        // 1.35.0（INS-002 / INS-005）：收尾阶段轨迹并保留原始退出码
        if (previous != null && !previous.finished()) {
            InstallStageLog.done(c, s.session, previous, ok ? 0 : 1, note);
            InstallDiagnostics.stageDone(c, s.session, s.flavorId, previous.id,
                    ok ? 0 : 1, elapsed, note);
        }
        InstallStageLog.begin(c, s.session, s.stage, note);
        InstallStageLog.done(c, s.session, s.stage, ok ? 0 : 1, note);
        InstallDiagnostics.stageDone(c, s.session, s.flavorId, s.stage.id,
                ok ? 0 : 1, elapsed, ok ? "安装完成" : "安装失败：" + note);
        if (!ok) {
            InstallDiagnostics.failure(c, s.session, s.flavorId,
                    previous == null ? "-" : previous.id, 1, elapsed, note);
        }
    }

    public static synchronized void clear(Context c) {
        try {
            File f = file(c);
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- 读

    /** 没有状态文件或读失败返回 null */
    public static Snapshot read(Context c) {
        try {
            File f = file(c);
            if (!f.exists() || f.length() > 16384) {
                return null;
            }
            Snapshot s = new Snapshot();
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if ("stage".equals(k)) {
                    s.stage = InstallStage.byId(v);
                } else if ("flavor".equals(k)) {
                    s.flavorId = v;
                } else if ("session".equals(k)) {
                    s.session = v;
                } else if ("startedAt".equals(k)) {
                    s.startedAt = parseLong(v);
                } else if ("updatedAt".equals(k)) {
                    s.updatedAt = parseLong(v);
                } else if ("archiveBytes".equals(k)) {
                    s.archiveBytes = parseLong(v);
                } else if ("archiveExpect".equals(k)) {
                    s.archiveExpect = parseLong(v);
                } else if ("tx".equals(k)) {
                    s.tx = v;
                } else if ("note".equals(k)) {
                    s.note = v;
                }
            }
            br.close();
            return s.stage == null ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 内部

    /** 1.35.0（INS-005）：以阶段轨迹里最后一次 START 的时间计算真实执行耗时 */
    private static long stageElapsed(Context c, String session, String stageId) {
        long start = 0;
        for (InstallStageLog.Record r : InstallStageLog.read(c)) {
            if ((session == null || session.isEmpty() || session.equals(r.session))
                    && stageId.equals(r.stage) && InstallStageLog.START.equals(r.status)) {
                start = r.at;
            }
        }
        return start <= 0 ? 0 : Math.max(0, System.currentTimeMillis() - start);
    }

    private static void write(Context c, Snapshot s) {
        File tmp = new File(Config.baseDir(c), "install.state.tmp");
        File dst = file(c);
        try {
            File p = dst.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            StringBuilder sb = new StringBuilder();
            sb.append("stage=").append(s.stage == null ? "" : s.stage.id).append('\n');
            sb.append("flavor=").append(s.flavorId == null ? "" : s.flavorId).append('\n');
            sb.append("session=").append(s.session == null ? "" : s.session).append('\n');
            sb.append("startedAt=").append(s.startedAt).append('\n');
            sb.append("updatedAt=").append(s.updatedAt).append('\n');
            sb.append("archiveBytes=").append(s.archiveBytes).append('\n');
            sb.append("archiveExpect=").append(s.archiveExpect).append('\n');
            sb.append("tx=").append(clean(s.tx)).append('\n');
            sb.append("note=").append(clean(s.note)).append('\n');
            FileOutputStream os = new FileOutputStream(tmp, false);
            os.write(sb.toString().getBytes("UTF-8"));
            os.flush();
            os.close();
            if (!tmp.renameTo(dst)) {
                // 某些文件系统不允许跨文件改名覆盖：退化为直接写
                FileOutputStream os2 = new FileOutputStream(dst, false);
                os2.write(sb.toString().getBytes("UTF-8"));
                os2.flush();
                os2.close();
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static String clean(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }
}
