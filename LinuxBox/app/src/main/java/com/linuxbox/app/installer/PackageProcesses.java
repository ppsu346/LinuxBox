package com.linuxbox.app.installer;

import android.content.Context;

import com.linuxbox.app.runtime.RuntimeHealthChecker;

import java.util.regex.Pattern;

/**
 * 1.34.0（P2）：探测「包管理进程是否正在运行」。
 *
 * 安全约束（蓝图 P2）：任何自动修复（删 pacman db.lck、删 .part、dpkg --configure -a）
 * 之前必须先确认没有包管理进程在跑，否则等于把正在写入的数据库掀翻。
 *
 * 由于 App 与 proot 同 uid，proot 跑的命令会直接出现在 Android 的 ps 里：
 *   proot 进程的 ARGS 里带整条 shell 命令（apt-get / dpkg / pacman ...），
 *   包管理器的子进程也以同名（dpkg、apt-get、pacman）出现。
 * 两类都要算「忙」。
 */
public final class PackageProcesses {

    /** 进程名直接就是包管理器的（proot 下 /usr/bin/apt-get 的进程名） */
    private static final String[] DIRECT = {
            "apt", "apt-get", "aptitude", "dpkg", "dpkg-deb", "dpkg-query",
            "pacman", "unattended-upgr", "packagekitd", "pamac-daemon"
    };

    /** proot 进程参数里带这些命令也算忙（命令可能还没 fork 出子进程） */
    private static final Pattern PROOT_ARGS = Pattern.compile(
            "(^|[\\s/;&|])(apt-get|apt|dpkg|pacman|pamac|yay|paru)([\\s;&|]|$)");

    private static final String[] APT_DIRECT = {
            "apt", "apt-get", "aptitude", "dpkg", "dpkg-deb", "dpkg-query",
            "unattended-upgr", "packagekitd"
    };
    private static final String[] PACMAN_DIRECT = {
            "pacman", "pamac-daemon", "yay", "paru"
    };

    /** apt 系命令参数特征 */
    private static final Pattern APT_ARGS = Pattern.compile(
            "(^|[\\s/;&|])(apt-get|apt|dpkg|aptitude|unattended-upgr)([\\s;&|]|$)");
    private static final Pattern PACMAN_ARGS = Pattern.compile(
            "(^|[\\s/;&|])(pacman|pamac|yay|paru)([\\s;&|]|$)");

    private PackageProcesses() {
    }

    /** 是否检测到包管理进程；ps 不可用时保守返回 true（宁可不动） */
    public static boolean busy() {
        String ps = RuntimeHealthChecker.listProcesses();
        if (ps.isEmpty()) {
            return true;
        }
        return busy(ps);
    }

    /**
     * 1.35.0（INS-004）：只判断指定包管理器的进程是否在跑。
     * 清理 dpkg 锁时只看 apt/dpkg 进程，清理 db.lck 时只看 pacman 进程，
     * 避免「另一套包管理器在跑」被误判成可清理或反之。
     */
    public static boolean busyFor(String manager) {
        boolean apt = !"pacman".equals(manager);
        String ps = RuntimeHealthChecker.listProcesses();
        if (ps.isEmpty()) {
            return true; // ps 不可用时保守认为忙
        }
        String[] direct = apt ? APT_DIRECT : PACMAN_DIRECT;
        Pattern args = apt ? APT_ARGS : PACMAN_ARGS;
        for (String raw : ps.split("\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")
                    || t.contains("system/bin/sh") || t.contains("ps -A -o NAME")) {
                continue;
            }
            int sp = t.indexOf(' ');
            String name = sp < 0 ? t : t.substring(0, sp);
            String arg = sp < 0 ? "" : t.substring(sp + 1);
            for (String d : direct) {
                if (name.equals(d)) {
                    return true;
                }
            }
            if ("proot".equals(name) && args.matcher(arg).find()) {
                return true;
            }
        }
        return false;
    }

    static boolean busy(String ps) {
        String[] lines = ps.split("\n");
        for (String raw : lines) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")) {
                continue;
            }
            if (t.contains("system/bin/sh") || t.contains("ps -A -o NAME")) {
                continue;
            }
            int sp = t.indexOf(' ');
            String name = sp < 0 ? t : t.substring(0, sp);
            String args = sp < 0 ? "" : t.substring(sp + 1);
            for (String d : DIRECT) {
                if (name.equals(d)) {
                    return true;
                }
            }
            if ("proot".equals(name) && PROOT_ARGS.matcher(args).find()) {
                return true;
            }
            // 直接跑在 Android 侧 shell 的包装（比如本 App 自己发的查询命令）不算
        }
        return false;
    }

    /** 调试用：列出被判定为包管理进程的行（不写入任何状态） */
    public static String describe() {
        String ps = RuntimeHealthChecker.listProcesses();
        if (ps.isEmpty()) {
            return "ps 不可用";
        }
        StringBuilder sb = new StringBuilder();
        for (String raw : ps.split("\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")) {
                continue;
            }
            if (t.contains("system/bin/sh") || t.contains("ps -A -o NAME")) {
                continue;
            }
            int sp = t.indexOf(' ');
            String name = sp < 0 ? t : t.substring(0, sp);
            String args = sp < 0 ? "" : t.substring(sp + 1);
            boolean hit = false;
            for (String d : DIRECT) {
                if (name.equals(d)) {
                    hit = true;
                }
            }
            if ("proot".equals(name) && PROOT_ARGS.matcher(args).find()) {
                hit = true;
            }
            if (hit) {
                sb.append(t, 0, Math.min(t.length(), 160)).append('\n');
            }
        }
        return sb.length() == 0 ? "无" : sb.toString().trim();
    }
}
