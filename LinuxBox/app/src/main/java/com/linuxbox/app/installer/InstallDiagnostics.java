package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.runtime.RuntimeLog;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 1.35.0（INS-005）：安装日志与诊断统一入口。
 *
 * 统一记录六项：安装阶段（stage）、当前发行版（flavor）、命令退出码（rc）、
 * 执行耗时（ms）、失败原因（detail）与恢复操作结果（event=RECOVERY）。
 *
 * 落盘位置：files/linux/logs/install-diagnostics.txt（追加，单次安装开头 reset）。
 * 每行格式：
 *   MM-dd HH:mm:ss.SSS [session] flavor=<id> stage=<id> event=<EVENT> rc=<n> ms=<n> detail=<脱敏文本>
 *
 * 安全约束：所有外部文本（命令 / 输出 / 异常原因）必须先经 {@link #redact(String)}，
 * 不输出密码、Token、密钥、Authorization 头或敏感配置内容；命令与输出还要限量截断。
 */
public final class InstallDiagnostics {

    public static final String STAGE_START = "STAGE_START";
    public static final String STAGE_DONE = "STAGE_DONE";
    public static final String COMMAND = "COMMAND";
    public static final String FAILURE = "FAILURE";
    public static final String RECOVERY = "RECOVERY";
    public static final String INFO = "INFO";

    /** 敏感键值：password / token / secret / api_key / authorization / bearer / credential ... */
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key|authorization|bearer|credential|private[_-]?key)"
                    + "([^\\s=:]*)\\s*[=:]\\s*[^\\s,;&|]+");
    /** URL 里的 user:pass@ */
    private static final Pattern URL_CRED = Pattern.compile("(?i)(://)[^/@\\s:]+:[^/@\\s]+@");

    private static final int MAX_DETAIL = 800;

    private InstallDiagnostics() {
    }

    public static File file(Context c) {
        return new File(RuntimeLog.logsDir(c), "install-diagnostics.txt");
    }

    /** 单次安装开始：清空旧报告并写会话头 */
    public static synchronized void reset(Context c, String session, String flavor) {
        try {
            File f = file(c);
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        } catch (Exception ignored) {
        }
        write(c, session, flavor, "-", INFO, 0, 0, "=== 安装诊断开始 ===");
    }

    public static void stageStart(Context c, String session, String flavor, String stage) {
        write(c, session, flavor, stage, STAGE_START, 0, 0, "");
    }

    public static void stageDone(Context c, String session, String flavor, String stage,
                                 int rc, long elapsedMs, String note) {
        write(c, session, flavor, stage, STAGE_DONE, rc, elapsedMs, note);
    }

    /** 容器内命令：保留原始退出码与脱敏后的输出尾部 */
    public static void command(Context c, String session, String flavor, String stage,
                               String command, int rc, long elapsedMs, String outputTail) {
        String detail = "cmd=" + truncate(redact(command), 200);
        if (outputTail != null && !outputTail.trim().isEmpty()) {
            detail += " out=" + truncate(redact(outputTail.trim().replace('\n', '|')), 500);
        }
        write(c, session, flavor, stage, COMMAND, rc, elapsedMs, detail);
    }

    public static void failure(Context c, String session, String flavor, String stage,
                               int rc, long elapsedMs, String reason) {
        write(c, session, flavor, stage, FAILURE, rc, elapsedMs, reason);
    }

    public static void recovery(Context c, String session, String flavor, String stage,
                                boolean ok, String action) {
        write(c, session, flavor, stage, RECOVERY, ok ? 0 : 1, 0, action);
    }

    public static void info(Context c, String session, String flavor, String stage, String text) {
        write(c, session, flavor, stage, INFO, 0, 0, text);
    }

    private static synchronized void write(Context c, String session, String flavor, String stage,
                                           String event, int rc, long ms, String detail) {
        try {
            File f = file(c);
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            StringBuilder sb = new StringBuilder();
            sb.append(stamp()).append(" [").append(safe(session)).append(']')
                    .append(" flavor=").append(safe(flavor))
                    .append(" stage=").append(safe(stage))
                    .append(" event=").append(event)
                    .append(" rc=").append(rc)
                    .append(" ms=").append(ms);
            String d = redact(detail);
            if (d != null && !d.isEmpty()) {
                sb.append(" detail=").append(truncate(d.replace('\n', '|').replace('\r', ' '), MAX_DETAIL));
            }
            sb.append('\n');
            FileOutputStream os = new FileOutputStream(f, true);
            os.write(sb.toString().getBytes("UTF-8"));
            os.flush();
            os.close();
        } catch (Exception ignored) {
        }
    }

    /**
     * 脱敏：把键=值形式的密钥 / 口令 / Token 与 URL 里的用户名密码替换为 ***，
     * 并统一压缩空白。用于所有可能来自命令输出、异常信息、配置片段的文本。
     */
    public static String redact(String s) {
        if (s == null) {
            return "";
        }
        String out = SECRET_KV.matcher(s).replaceAll("$1$2=***");
        out = URL_CRED.matcher(out).replaceAll("$1***@");
        return out.replace('\t', ' ');
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String safe(String s) {
        return s == null || s.isEmpty() ? "-" : s.replace(' ', '_').replace('\n', '_');
    }

    private static String stamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }
}
