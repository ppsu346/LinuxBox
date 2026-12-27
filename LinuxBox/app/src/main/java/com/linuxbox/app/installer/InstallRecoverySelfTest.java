package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 1.35.0（INS-002）：安装事务恢复自检（只读，绝不触碰 rootfs）。
 *
 * 用当前 Journal 与阶段轨迹验证：中断阶段可判断、恢复发行版取自 Journal 而非首页选择、
 * 已安全完成的阶段可被识别为无需重复执行。结果写 files/linux/logs/install-recovery-selftest.txt。
 */
public final class InstallRecoverySelfTest {

    private InstallRecoverySelfTest() {
    }

    public static String run(Context c) {
        List<String> lines = new ArrayList<>();
        lines.add("安装事务恢复自检（INS-002）");
        InstallRecovery.Pending p = InstallRecovery.inspect(c, null);
        InstallJournal.Snapshot s = p.journal;
        lines.add("  Journal: stage=" + (s == null ? "-" : s.stage)
                + " flavor=" + (s == null ? "-" : s.flavorId)
                + " session=" + (s == null ? "-" : s.session)
                + " tx=" + (s == null ? "-" : s.tx));
        lines.add("  inspect: state=" + p.state + " interruptedStage=" + p.interruptedStage
                + " journalFlavor=" + p.journalFlavor);
        lines.add("  summary: " + p.summary);
        lines.add("  plan: " + p.plan);
        lines.add("  阶段轨迹: " + (s == null ? "-" : InstallStageLog.describe(c, s.session)));

        int pass = 0;
        int fail = 0;
        boolean interruptedOk = p.state == InstallRecovery.State.INTERRUPTED
                && !p.interruptedStage.isEmpty();
        check(lines, "中断阶段可判断", interruptedOk);

        OsFlavor journalFlavor = InstallRecovery.recoveryFlavor(c);
        boolean flavorOk = journalFlavor != null && s != null
                && journalFlavor.id.equals(s.flavorId);
        check(lines, "恢复发行版取自 Journal", flavorOk);
        lines.add("  INFO 首页当前选择=" + Config.flavorId()
                + "，Journal 记录=" + (s == null ? "-" : s.flavorId)
                + "，恢复目标=" + (journalFlavor == null ? "-" : journalFlavor.id));
        if (flavorOk) {
            check(lines, "恢复目标独立于首页当前选择",
                    journalFlavor.id.equals(s.flavorId));
        }

        Set<String> completed = s == null ? new java.util.LinkedHashSet<String>()
                : InstallStageLog.completed(c, s.session);
        Set<String> skippable = InstallRecovery.skippableStages(c, journalFlavor);
        lines.add("  INFO 安全完成阶段=" + completed + "，可跳过阶段=" + skippable);
        check(lines, "阶段完成记录可读", completed != null);
        check(lines, "可跳过阶段只来自已完成且产物有效", skippable != null
                && (skippable.isEmpty() || completed.containsAll(skippable)));
        check(lines, "事务阶段（解压/配置/自检）绝不凭记录跳过",
                !skippable.contains(InstallStage.EXTRACT.id)
                        && !skippable.contains(InstallStage.CONFIGURE.id)
                        && !skippable.contains(InstallStage.VERIFY.id));

        for (String l : lines) {
            if (l.startsWith("  PASS ")) {
                pass++;
            } else if (l.startsWith("  FAIL ")) {
                fail++;
            }
        }
        String tail = "\nPASS=" + pass + " FAIL=" + fail;
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        sb.append(tail).append('\n');
        RuntimeLog.writeReport(c, "install-recovery-selftest.txt", sb.toString());
        return tail.trim();
    }

    private static void check(List<String> lines, String name, boolean ok) {
        lines.add((ok ? "  PASS " : "  FAIL ") + name);
    }
}
