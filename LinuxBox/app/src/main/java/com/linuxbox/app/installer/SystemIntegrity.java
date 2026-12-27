package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.ProotShell;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 1.34.0（P2 / IN-004~IN-007）：系统完整性检测与「安全修复」。
 *
 * 检测（只读）：rootfs 结构、桌面启动脚本、包管理器状态（委托 {@link PackageManagerCheck}）。
 * 修复（有前提）：任何改动前先经 {@link PackageProcesses#busy()} 确认没有包管理进程；
 * 检测到进程就只报告、不动手 —— 蓝图 P2 的硬约束：
 *   「不要为了自动修复而直接删除所有锁文件。必须先确认对应包管理进程不存在。」
 *
 * 修复动作只有两类，都可重复执行、可回滚理解：
 *   1. pacman：无 pacman 进程时删 var/lib/pacman/db.lck、删 var/cache/pacman/pkg/*.part
 *   2. apt：无 apt/dpkg 进程且当前 rootfs 就是该系统时，对异常条目执行 dpkg --configure -a
 *      （只做「解包后收尾」，不做删除、不强制覆盖）
 */
public final class SystemIntegrity {

    public interface Sink {
        void log(String line);
    }

    public static final class Report {
        public String flavorId = "";
        public final List<PackageManagerCheck.Item> items = new ArrayList<>();
        public PackageManagerCheck.Result pkg;

        public int failCount() {
            int n = 0;
            for (PackageManagerCheck.Item it : items) {
                if (it.level == PackageManagerCheck.FAIL) {
                    n++;
                }
            }
            return n;
        }

        public int warnCount() {
            int n = 0;
            for (PackageManagerCheck.Item it : items) {
                if (it.level == PackageManagerCheck.WARN) {
                    n++;
                }
            }
            return n;
        }

        public boolean healthy() {
            return failCount() == 0;
        }

        public String summary() {
            if (failCount() > 0) {
                return "异常（失败 " + failCount() + " 项，告警 " + warnCount() + " 项）";
            }
            return warnCount() > 0 ? "可用（告警 " + warnCount() + " 项）" : "正常";
        }

        public String toText() {
            StringBuilder sb = new StringBuilder();
            sb.append("系统完整性检查 · ").append(flavorId).append('\n');
            sb.append("结论：").append(summary()).append("\n\n");
            for (PackageManagerCheck.Item it : items) {
                sb.append(it.line()).append('\n');
            }
            if (pkg != null && !pkg.missingBinaries.isEmpty()) {
                sb.append("\n已安装但二进制缺失：\n");
                for (String s : pkg.missingBinaries) {
                    sb.append("  - ").append(s).append('\n');
                }
            }
            if (pkg != null && !pkg.dpkgBadStatus.isEmpty()) {
                sb.append("\ndpkg 异常条目：\n");
                for (String s : pkg.dpkgBadStatus) {
                    sb.append("  - ").append(s).append('\n');
                }
            }
            return sb.toString();
        }
    }

    public static final class RepairResult {
        public boolean busy;
        /** 1.35.0（INS-004）：修复命令的原始退出码，-1 表示未执行 */
        public int exitCode = -1;
        public final List<String> actions = new ArrayList<>();
        public final List<String> skipped = new ArrayList<>();
        /** 1.35.0（INS-004）：按检测结果给出的恢复建议 */
        public final List<String> advice = new ArrayList<>();

        public int count() {
            return actions.size();
        }
    }

    private SystemIntegrity() {
    }

    // ---------------------------------------------------------------- 检测

    public static Report check(Context c, OsFlavor flavor) {
        Report r = new Report();
        r.flavorId = flavor.id;
        File rootfs = Config.rootfsDir(c, flavor);
        if (!rootfs.isDirectory()) {
            r.items.add(new PackageManagerCheck.Item("rootfs", "rootfs 目录",
                    PackageManagerCheck.FAIL, "不存在：" + rootfs.getAbsolutePath()));
            return r;
        }
        boolean bash = new File(rootfs, "usr/bin/bash").exists() || new File(rootfs, "bin/bash").exists();
        boolean release = new File(rootfs, "etc/os-release").exists();
        r.items.add(new PackageManagerCheck.Item("rootfs", "rootfs 结构",
                bash && release ? PackageManagerCheck.OK : PackageManagerCheck.FAIL,
                "bash=" + (bash ? "有" : "无") + " os-release=" + (release ? "有" : "无")));

        File start = new File(rootfs, "root/start-desktop.sh");
        r.items.add(new PackageManagerCheck.Item("start-script", "桌面启动脚本",
                start.exists() && start.canExecute() ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                start.exists() ? (start.canExecute() ? "存在且可执行" : "存在但不可执行") : "缺失（首次安装桌面时会写入）"));

        r.pkg = PackageManagerCheck.check(c, flavor);
        r.items.addAll(r.pkg.items);
        return r;
    }

    /** 检测并写入 files/linux/logs/integrity-<flavor>.txt */
    public static Report checkAndLog(Context c, OsFlavor flavor) {
        Report r = check(c, flavor);
        RuntimeLog.writeReport(c, "integrity-" + flavor.id + ".txt", r.toText());
        return r;
    }

    // ---------------------------------------------------------------- 修复

    /** 只清残留锁与 .part（不跑 dpkg --configure），可用于启动前、健康检查后的自动恢复 */
    public static RepairResult repairStaleLocks(Context c, OsFlavor flavor, Sink log) {
        return repair(c, flavor, false, log);
    }

    /** 完整安全修复：锁 / .part + dpkg --configure -a（仅在确认无包管理进程时） */
    public static RepairResult repairSafe(Context c, OsFlavor flavor, Sink log) {
        return repair(c, flavor, true, log);
    }

    private static RepairResult repair(Context c, OsFlavor flavor, boolean allowDpkgConfigure, Sink log) {
        RepairResult rr = new RepairResult();
        File rootfs = Config.rootfsDir(c, flavor);
        if (!rootfs.isDirectory()) {
            return rr;
        }
        // 1.35.0（INS-004）：只关心目标包管理器的进程（apt 锁看 apt/dpkg，db.lck 看 pacman）
        String manager = flavor.isApt() ? "apt" : "pacman";
        PackageManagerCheck.Result pr = PackageManagerCheck.check(c, flavor);
        rr.advice.addAll(pr.advice);
        if (PackageProcesses.busyFor(manager) || PackageManagerCheck.HELD.equals(pr.lockState)) {
            rr.busy = true;
            rr.skipped.add("检测到 " + manager + " 进程或锁被持有（" + pr.lockState
                    + "），跳过自动修复，绝不删除在用的锁文件");
            if (log != null) {
                log.log("  （检测到 " + manager + " 进程或锁被持有，跳过自动修复）");
            }
            return rr;
        }

        if (flavor.isApt()) {
            if (!pr.dpkgBadStatus.isEmpty()) {
                if (!allowDpkgConfigure) {
                    rr.skipped.add("dpkg 有 " + pr.dpkgBadStatus.size() + " 个异常条目（本次不执行 dpkg --configure -a）");
                } else if (!flavor.id.equals(Config.flavorId())) {
                    rr.skipped.add("dpkg 有 " + pr.dpkgBadStatus.size() + " 个异常条目，但 " + flavor.id
                            + " 不是当前系统，未执行修复");
                } else {
                    try {
                        String out = ProotShell.runForOutputLogged(c, "-", "installer",
                                "DEBIAN_FRONTEND=noninteractive dpkg --configure -a 2>&1 | tail -15; echo DPKG_RC=${PIPESTATUS[0]}",
                                120000);
                        String tail = out == null ? "" : out.trim();
                        rr.exitCode = PackageFailure.exitCodeOf("DPKG_RC=" + extractRc(tail));
                        rr.actions.add("dpkg --configure -a 已执行（rc=" + rr.exitCode + "）："
                                + tail.replace("\n", " | "));
                        InstallDiagnostics.command(c, "-", flavor.id, "repair",
                                "dpkg --configure -a", rr.exitCode, 0, tail);
                        if (log != null) {
                            log.log("  ✓ 已尝试收尾未完成的 dpkg 配置（rc=" + rr.exitCode + "）："
                                    + tail.replace("\n", " | "));
                        }
                    } catch (Exception e) {
                        rr.skipped.add("dpkg --configure -a 执行失败：" + e.getMessage());
                    }
                }
            }
            return rr;
        }

        // pacman：锁与 .part。删除前二次确认「无 pacman 进程 + 锁仍为 STALE」
        File lock = new File(rootfs, "var/lib/pacman/db.lck");
        if (lock.exists()) {
            PackageManagerCheck.Result confirm = PackageManagerCheck.check(c, flavor);
            if (PackageManagerCheck.STALE.equals(confirm.lockState)
                    && !PackageProcesses.busyFor("pacman")) {
                if (lock.delete()) {
                    rr.actions.add("清理残留 pacman 锁：var/lib/pacman/db.lck（二次确认无 pacman 进程）");
                    InstallDiagnostics.recovery(c, "-", flavor.id, "repair", true,
                            "清理 STALE 的 db.lck（二次确认无 pacman 进程）");
                    if (log != null) {
                        log.log("  ✓ 已清理残留 pacman 数据库锁（二次确认无 pacman 进程）");
                    }
                } else {
                    rr.skipped.add("无法删除 pacman 锁文件：" + lock.getAbsolutePath());
                }
            } else {
                rr.skipped.add("db.lck 状态=" + confirm.lockState + "，可能已被活动进程使用，保留不删");
            }
        }
        File cache = new File(rootfs, "var/cache/pacman/pkg");
        File[] fs = cache.isDirectory() ? cache.listFiles() : null;
        int parts = 0;
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().endsWith(".part") && f.delete()) {
                    parts++;
                }
            }
        }
        if (parts > 0) {
            rr.actions.add("清理 " + parts + " 个 pacman .part 残留下载");
            if (log != null) {
                log.log("  ✓ 已清理 " + parts + " 个 .part 残留下载");
            }
        }
        return rr;
    }

    /** 从 dpkg --configure -a 的输出里取原始退出码文本 */
    private static String extractRc(String tail) {
        int i = tail.lastIndexOf("DPKG_RC=");
        if (i < 0) {
            return "-1";
        }
        String s = tail.substring(i + "DPKG_RC=".length()).trim();
        int end = 0;
        while (end < s.length() && (Character.isDigit(s.charAt(end)) || s.charAt(end) == '-')) {
            end++;
        }
        return end == 0 ? "-1" : s.substring(0, end);
    }

    /**
     * 运行时（进入桌面前）的轻量检查：只处理 pacman 残留锁 / .part。
     * 成功动作写入 runtime.log，避免静默修改。
     */
    public static void repairOnRuntimeStart(Context c, OsFlavor flavor, String sessionId) {
        try {
            RepairResult rr = repairStaleLocks(c, flavor, null);
            for (String a : rr.actions) {
                RuntimeLog.write(c, sessionId, "integrity", a);
            }
            if (rr.busy) {
                RuntimeLog.write(c, sessionId, "integrity", "package manager busy, skip stale-lock cleanup");
            }
        } catch (Exception ignored) {
        }
    }
}
