package com.linuxbox.app.installer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 1.35.0（INS-004）：包管理器失败分类。
 *
 * 正确区分「安装失败 / 网络失败 / 锁冲突 / 数据库损坏」，并给出可执行的恢复建议。
 * 判定依据：命令原始退出码 + 输出特征 + {@link PackageManagerCheck} 的只读检测结果，
 * 不做任何文件修改；原始退出码与脱敏后的输出由 {@link InstallDiagnostics#command} 保留。
 */
public final class PackageFailure {

    public enum Kind {
        NETWORK("网络失败"),
        LOCK_CONFLICT("锁冲突"),
        DB_CORRUPT("数据库损坏"),
        INSTALL_FAILED("安装失败"),
        UNKNOWN("原因不明");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    public static final class Info {
        public Kind kind = Kind.UNKNOWN;
        public int exitCode = -1;
        public String reason = "";
        public final List<String> advice = new ArrayList<>();

        public String toText() {
            StringBuilder sb = new StringBuilder();
            sb.append("分类：").append(kind.label).append("，原始退出码：").append(exitCode);
            if (!reason.isEmpty()) {
                sb.append("，依据：").append(reason);
            }
            for (String a : advice) {
                sb.append("\n  建议：").append(a);
            }
            return sb.toString();
        }
    }

    private static final Pattern RC_TEXT = Pattern.compile("(?i)(退出码|exit\\s*code|rc)[^0-9-]{0,12}(-?\\d+)");

    private static final String[] LOCK_HINTS = {
            "could not get lock", "unable to lock", "database is locked", "db.lck",
            "resource temporarily unavailable", "waiting for lock", "锁定", "另一个进程"
    };
    private static final String[] NETWORK_HINTS = {
            "could not resolve", "temporary failure resolving", "connection timed out",
            "connection refused", "failed to retrieve", "failed retrieving", "unable to fetch",
            "network is unreachable", "could not connect", "download failed", "网络不可达",
            "无法解析", "连接超时", "404", "503", "dns"
    };
    private static final String[] DB_HINTS = {
            "dpkg: error", "status database", "files list file", "is corrupt", "corrupted",
            "failed to commit transaction", "could not open database", "database file",
            "failed to initialize alpm", "invalid or corrupted database", "no package database"
    };

    private PackageFailure() {
    }

    /** 从异常文本里提取原始退出码（如「安装命令退出码 100」），取不到返回 -1 */
    public static int exitCodeOf(String message) {
        if (message == null) {
            return -1;
        }
        Matcher m = RC_TEXT.matcher(message);
        return m.find() ? Integer.parseInt(m.group(2)) : -1;
    }

    public static Info classify(int exitCode, String output, PackageManagerCheck.Result pkg) {
        Info info = new Info();
        info.exitCode = exitCode;
        String text = InstallDiagnostics.redact(output == null ? "" : output).toLowerCase();
        boolean apt = pkg == null || pkg.isApt;
        String pm = apt ? "apt / dpkg" : "pacman";

        if (hasAny(text, LOCK_HINTS) || (pkg != null && PackageManagerCheck.HELD.equals(pkg.lockState))) {
            info.kind = Kind.LOCK_CONFLICT;
            info.reason = "输出包含锁冲突特征，或检测到锁被活动进程持有";
            info.advice.add("等待正在运行的 " + pm + " 进程结束后重试，不要删除仍被使用的锁文件");
            if (apt) {
                info.advice.add("确认无进程后可在「打开终端」执行：dpkg --configure -a；"
                        + "不要手动删除 /var/lib/dpkg/lock* 或 /var/cache/apt/archives/lock");
            } else {
                info.advice.add("确认无 pacman 进程后，由本 App 的安全修复清理 /var/lib/pacman/db.lck；"
                        + "也可在终端执行：rm /var/lib/pacman/db.lck（务必先确认 ps 无 pacman）");
            }
            return info;
        }

        if (hasAny(text, DB_HINTS) || (pkg != null && pkg.databaseCorrupt())) {
            info.kind = Kind.DB_CORRUPT;
            info.reason = "输出包含数据库损坏特征，或本地包数据库检测失败";
            if (apt) {
                info.advice.add("在「打开终端」依次尝试：dpkg --configure -a、apt-get -f install、apt-get update");
            } else {
                info.advice.add("在「打开终端」依次尝试：pacman -Syy、pacman -Syu --needed；"
                        + "确认无 pacman 进程后再清 db.lck");
            }
            info.advice.add("数据库仍无法修复时，建议重装该系统（不会影响其它两套系统）");
            return info;
        }

        if (hasAny(text, NETWORK_HINTS)) {
            info.kind = Kind.NETWORK;
            info.reason = "输出包含解析 / 连接 / 下载失败特征";
            info.advice.add("确认平板网络可用后重试；软件源由 App 写入，可在「打开终端」执行 "
                    + (apt ? "apt-get update" : "pacman -Syy") + " 验证连通性");
            info.advice.add("镜像域名解析失败时 App 会把解析结果写进 rootfs 的 /etc/hosts，可重试一次");
            return info;
        }

        if (exitCode != 0 && exitCode != -1) {
            info.kind = Kind.INSTALL_FAILED;
            info.reason = "命令以非零退出码结束，且无网络 / 锁 / 数据库特征";
            if (apt) {
                info.advice.add("在「打开终端」执行 apt-get -f install 修复依赖后重试");
            } else {
                info.advice.add("在「打开终端」执行 pacman -Syy 后重试，注意不要中断事务");
            }
            info.advice.add("原始退出码 " + exitCode + " 与脱敏输出已写入 install-diagnostics.txt");
            return info;
        }

        info.kind = Kind.UNKNOWN;
        info.reason = "输出为空或未匹配到已知特征，保留原始退出码与日志供进一步排查";
        info.advice.add("查看 install-diagnostics.txt 的 COMMAND / FAILURE 行与 files/linux/logs/installer.log");
        return info;
    }

    private static boolean hasAny(String text, String[] hints) {
        if (text.isEmpty()) {
            return false;
        }
        for (String h : hints) {
            if (text.contains(h)) {
                return true;
            }
        }
        return false;
    }
}
