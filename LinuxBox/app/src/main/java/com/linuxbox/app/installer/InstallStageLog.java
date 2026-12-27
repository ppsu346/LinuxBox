package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.Config;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 1.35.0（INS-002）：安装阶段级记录（开始 / 完成 / 中断）。
 *
 * 与 {@link InstallJournal} 的「当前阶段」不同，这里保留一条按时间追加的阶段轨迹，
 * 落在 files/linux/install.stages。强杀应用后文件仍在，下次启动可精确判断
 * 「最后开始但未完成的阶段」，且能列出「安全完成、无需重复执行」的阶段。
 *
 * 每行：stage=&lt;id&gt;|status=START|DONE|INTERRUPTED|session=&lt;sid&gt;|at=&lt;ms&gt;|rc=&lt;n&gt;|note=&lt;脱敏单行&gt;
 * 写入是单次 append + flush，进程被杀最多丢最后一行，不会破坏已有记录。
 */
public final class InstallStageLog {

    public static final String START = "START";
    public static final String DONE = "DONE";
    public static final String INTERRUPTED = "INTERRUPTED";

    public static final class Record {
        public String stage = "";
        public String status = "";
        public String session = "";
        public long at;
        public int rc;
        public String note = "";
    }

    private InstallStageLog() {
    }

    public static File file(Context c) {
        return new File(Config.baseDir(c), "install.stages");
    }

    /** 新一次安装开始时清空轨迹（Journal 本身仍保留上次结果用于恢复判断） */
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

    /**
     * 记录一个阶段开始；若上一次开始后没有完成，先补一条 INTERRUPTED，
     * 这样崩溃 / 强杀后的阶段轨迹不会留下「悬空 START」被误判为完成。
     */
    public static synchronized void begin(Context c, String session, InstallStage stage, String note) {
        if (stage == null) {
            return;
        }
        List<Record> all = read(c);
        Record open = openStage(all, session);
        if (open != null) {
            append(c, open.stage, INTERRUPTED, session, -1,
                    "上一次 " + open.stage + " 未完成即被中断");
        }
        append(c, stage.id, START, session, 0, note);
    }

    /** 记录一个阶段完成（rc=0 视为安全完成） */
    public static synchronized void done(Context c, String session, InstallStage stage,
                                         int rc, String note) {
        if (stage == null) {
            return;
        }
        append(c, stage.id, DONE, session, rc, note);
    }

    /** 最近一次开始但没有 DONE/INTERRUPTED 的阶段；没有则返回空串 */
    public static String interruptedStage(Context c, String session) {
        Record r = openStage(read(c), session);
        return r == null ? "" : r.stage;
    }

    /** 本次会话中已安全完成（DONE 且 rc=0）的阶段集合 */
    public static Set<String> completed(Context c, String session) {
        Set<String> out = new LinkedHashSet<>();
        for (Record r : read(c)) {
            if (DONE.equals(r.status) && r.rc == 0 && (session == null || session.isEmpty()
                    || session.equals(r.session))) {
                out.add(r.stage);
            }
        }
        return out;
    }

    /** 供恢复摘要使用：阶段轨迹的文本描述 */
    public static String describe(Context c, String session) {
        List<Record> all = read(c);
        if (all.isEmpty()) {
            return "无阶段记录";
        }
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, all.size() - 12);
        for (int i = from; i < all.size(); i++) {
            Record r = all.get(i);
            sb.append(r.stage).append(':').append(r.status);
            if (r.rc != 0) {
                sb.append("(rc=").append(r.rc).append(')');
            }
            sb.append(' ');
        }
        Record open = openStage(all, session);
        if (open != null) {
            sb.append("← 未完成：").append(open.stage);
        }
        return sb.toString().trim();
    }

    public static List<Record> read(Context c) {
        List<Record> out = new ArrayList<>();
        try {
            File f = file(c);
            if (!f.exists() || f.length() > 65536) {
                return out;
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                Record r = parse(line);
                if (r != null) {
                    out.add(r);
                }
            }
            br.close();
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---------------------------------------------------------------- 内部

    private static Record openStage(List<Record> all, String session) {
        Record open = null;
        for (Record r : all) {
            if (session != null && !session.isEmpty() && !session.equals(r.session)) {
                continue;
            }
            if (START.equals(r.status)) {
                open = r;
            } else if (DONE.equals(r.status) || INTERRUPTED.equals(r.status)) {
                if (open != null && open.stage.equals(r.stage)) {
                    open = null;
                }
            }
        }
        return open;
    }

    private static void append(Context c, String stage, String status, String session,
                               int rc, String note) {
        try {
            File f = file(c);
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            StringBuilder sb = new StringBuilder();
            sb.append("stage=").append(stage)
                    .append("|status=").append(status)
                    .append("|session=").append(session == null ? "-" : session)
                    .append("|at=").append(System.currentTimeMillis())
                    .append("|rc=").append(rc)
                    .append("|note=").append(InstallDiagnostics.redact(note)
                            .replace('|', '/').replace('\n', ' ').replace('\r', ' '))
                    .append('\n');
            FileOutputStream os = new FileOutputStream(f, true);
            os.write(sb.toString().getBytes("UTF-8"));
            os.flush();
            os.close();
        } catch (Exception ignored) {
        }
    }

    private static Record parse(String line) {
        try {
            String[] parts = line.split("\\|", -1);
            if (parts.length < 4) {
                return null;
            }
            Record r = new Record();
            for (String p : parts) {
                int eq = p.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = p.substring(0, eq);
                String v = p.substring(eq + 1);
                if ("stage".equals(k)) {
                    r.stage = v;
                } else if ("status".equals(k)) {
                    r.status = v;
                } else if ("session".equals(k)) {
                    r.session = v;
                } else if ("at".equals(k)) {
                    r.at = parseLong(v);
                } else if ("rc".equals(k)) {
                    r.rc = (int) parseLong(v);
                } else if ("note".equals(k)) {
                    r.note = v;
                }
            }
            return r.stage.isEmpty() || r.status.isEmpty() ? null : r;
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }
}
