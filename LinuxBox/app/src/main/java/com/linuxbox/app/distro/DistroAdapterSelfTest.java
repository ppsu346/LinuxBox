package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.util.ArrayList;
import java.util.List;

/**
 * 1.35.0（INS-003）：发行版适配器一致性自检（只读，不改 rootfs）。
 *
 * 核对六项统一元数据是否齐全、是否与真实包管理器匹配，尤其保证
 * 「Ubuntu/Mint 的 apt 处理逻辑不会被套用到 CachyOS 的 pacman」。
 * 结果写 files/linux/logs/distro-adapter-selftest.txt。
 */
public final class DistroAdapterSelfTest {

    private DistroAdapterSelfTest() {
    }

    public static String run(Context c) {
        List<String> lines = new ArrayList<>();
        int pass = 0;
        int fail = 0;
        lines.add("发行版适配器统一自检（INS-003）");
        for (DistroAdapter a : DistroAdapters.all()) {
            OsFlavor f = OsFlavor.byId(a.flavorId());
            DistroProfile p = a.profile();
            String tag = a.flavorId();
            check(lines, tag, "flavorId 与 OsFlavor 对应", f != null && f.id.equals(a.flavorId()));
            boolean pmOk = f != null && ("apt".equals(a.getPackageManager()) == f.isApt());
            check(lines, tag, "包管理器标识与发行版一致", pmOk);
            check(lines, tag, "六项元数据完整且初始化流程含统一六步", p.complete());
            check(lines, tag, "软件源路径与包管理器匹配（不串用）", p.sourcesMatchManager());
            check(lines, tag, "锁路径与包管理器匹配", p.locksMatchManager());
            check(lines, tag, "桌面启动命令指向 start-desktop.sh",
                    a.desktopLaunchCommand() != null && a.desktopLaunchCommand().contains("start-desktop.sh"));
            String flow = a.initFlow(c);
            check(lines, tag, "统一初始化流程可输出且顺序完整",
                    flow != null && flow.contains("sources") && flow.contains("desktop")
                            && flow.indexOf("sources") < flow.indexOf("desktop"));
            check(lines, tag, "健康检查入口与包管理器一致",
                    p.healthCheckEntry.toLowerCase().contains(a.getPackageManager()));

            String cmd = a.buildInstallCommand("pkg-a pkg-b", 2);
            boolean cmdOk = p.isApt()
                    ? cmd.contains("apt-get install") && !cmd.contains("pacman -S")
                    : cmd.contains("pacman -S") && !cmd.contains("apt-get install");
            check(lines, tag, "装包命令不套用另一套包管理器", cmdOk);
            try {
                com.linuxbox.app.installer.SystemIntegrity.Report rep = a.checkSystem(c);
                check(lines, tag, "checkSystem 只读可执行", rep != null);
                if (rep != null && rep.pkg != null) {
                    for (com.linuxbox.app.installer.PackageManagerCheck.Item it : rep.pkg.items) {
                        if ("pkg-lock".equals(it.key)) {
                            lines.add("  INFO [" + tag + "] 锁状态=" + rep.pkg.lockState
                                    + " 持有进程=" + rep.pkg.lockHeldByProcess + " 项=" + it.line());
                        }
                    }
                    lines.add("  INFO [" + tag + "] 恢复建议=" + rep.pkg.advice);
                }
            } catch (Exception e) {
                check(lines, tag, "checkSystem 只读可执行", false);
            }
            lines.add("  profile[" + tag + "]：" + p.toText().replace('\n', ' '));
        }
        // INS-004：失败分类样本（只读字符串，不起容器、不改文件）
        lines.add("");
        lines.add("失败分类样本（INS-004）");
        check(lines, "classify", "网络失败可识别", sample("Could not resolve host mirrors.aliyun.com", 100)
                == com.linuxbox.app.installer.PackageFailure.Kind.NETWORK);
        check(lines, "classify", "锁冲突可识别", sample("Could not get lock /var/lib/dpkg/lock-frontend", 100)
                == com.linuxbox.app.installer.PackageFailure.Kind.LOCK_CONFLICT);
        check(lines, "classify", "数据库损坏可识别", sample("dpkg: error: status database is corrupt", 2)
                == com.linuxbox.app.installer.PackageFailure.Kind.DB_CORRUPT);
        check(lines, "classify", "普通安装失败可识别", sample("E: Sub-process returned an error code", 100)
                == com.linuxbox.app.installer.PackageFailure.Kind.INSTALL_FAILED);
        check(lines, "classify", "保留原始退出码", com.linuxbox.app.installer.PackageFailure
                .exitCodeOf("安装命令退出码 100") == 100);
        // INS-005：脱敏与退出码/耗时字段
        lines.add("");
        lines.add("诊断脱敏样例（INS-005）");
        String red = com.linuxbox.app.installer.InstallDiagnostics.redact(
                "curl -u user:pwd https://x --header 'Authorization: Bearer abc' password=secret token=abcd");
        check(lines, "redact", "口令/Token/Authorization 不出现在日志",
                !red.contains("Bearer abc") && !red.contains("password=secret")
                        && !red.contains("token=abcd") && red.contains("***"));
        for (String l : lines) {
            if (l.startsWith("  PASS")) {
                pass++;
            } else if (l.startsWith("  FAIL")) {
                fail++;
            }
        }
        String tail = "\nPASS=" + pass + " FAIL=" + fail;
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        sb.append(tail).append('\n');
        RuntimeLog.writeReport(c, "distro-adapter-selftest.txt", sb.toString());
        return tail.trim();
    }

    private static com.linuxbox.app.installer.PackageFailure.Kind sample(String output, int rc) {
        return com.linuxbox.app.installer.PackageFailure.classify(rc, output, null).kind;
    }

    private static void check(List<String> lines, String tag, String name, boolean ok) {
        lines.add((ok ? "  PASS " : "  FAIL ") + "[" + tag + "] " + name);
    }
}
