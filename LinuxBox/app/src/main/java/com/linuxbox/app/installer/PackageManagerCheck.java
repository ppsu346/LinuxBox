package com.linuxbox.app.installer;

import android.content.Context;
import android.system.Os;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * 1.34.0（P2 / IN-004、IN-005）：包管理器状态检查（只读）。
 *
 * 只做检测、不改任何文件；修复动作在 {@link SystemIntegrity#repairSafe} 里，
 * 且必须先经 {@link PackageProcesses#busy()} 确认没有包管理进程在跑。
 *
 * 检测内容：
 *   apt 系（Ubuntu / Mint）：
 *     - var/lib/dpkg/status 是否存在
 *     - 半配置 / 已解包未配置 / 触发器等异常 Status 条目（区分具体状态）
 *     - 「已安装但二进制缺失」：核心包的 .list 里记录的 /usr/bin、/bin、/usr/sbin、/sbin 文件
 *       在 rootfs 里不存在（1.33.7 用户反馈过的 dpkg 假安装问题）
 *   pacman 系（CachyOS）：
 *     - var/lib/pacman/local 本地数据库是否存在、条目数
 *     - var/lib/pacman/db.lck 残留（有锁 + 无 pacman 进程 = 可安全清理）
 *     - var/cache/pacman/pkg/*.part 残留下载
 *     - var/lib/pacman/sync/*.db 是否已同步（0 个只告警）
 */
public final class PackageManagerCheck {

    /** 结果项级别 */
    public static final int OK = 0;
    public static final int WARN = 1;
    public static final int FAIL = 2;

    /** 1.35.0（INS-004）：锁状态 —— 无锁 / 残留锁（无进程）/ 被活动进程持有 */
    public static final String NONE = "NONE";
    public static final String STALE = "STALE";
    public static final String HELD = "HELD";

    private static final String[] APT_LOCKS = {
            "var/lib/dpkg/lock-frontend", "var/lib/dpkg/lock",
            "var/cache/apt/archives/lock", "var/lib/apt/lists/lock"
    };
    private static final String[] PACMAN_LOCKS = {"var/lib/pacman/db.lck"};

    public static final class Item {
        public final String key;
        public final String name;
        public final int level;
        public final String detail;

        public Item(String key, String name, int level, String detail) {
            this.key = key;
            this.name = name;
            this.level = level;
            this.detail = detail;
        }

        public String line() {
            return (level == OK ? "✓ " : level == FAIL ? "✗ " : "! ") + name + "：" + detail;
        }
    }

    public static final class Result {
        public String flavorId = "";
        public boolean isApt = true;
        public final List<Item> items = new ArrayList<>();

        /** dpkg 异常状态条目明细（package: status），供修复/日志展示 */
        public final List<String> dpkgBadStatus = new ArrayList<>();
        /** 已安装但二进制缺失的包（package: 第一个缺失路径） */
        public final List<String> missingBinaries = new ArrayList<>();
        /** pacman .part 文件数 */
        public int partFiles;
        /** pacman 锁文件是否存在 */
        public boolean pacmanLock;
        /** pacman local 数据库条目数 */
        public int pacmanLocalCount;
        /** 1.35.0（INS-004）：锁状态 NONE / STALE / HELD */
        public String lockState = NONE;
        /** 锁是否被活动包管理进程持有（HELD 时绝不可清理） */
        public boolean lockHeldByProcess;
        /** 实际存在的锁文件（相对 rootfs） */
        public final List<String> lockPaths = new ArrayList<>();
        /** 可执行的恢复建议（只读检测产出，不执行动作） */
        public final List<String> advice = new ArrayList<>();

        /** 本地包数据库或 dpkg 状态出现核心损坏 */
        public boolean databaseCorrupt() {
            for (Item it : items) {
                if (it.level == FAIL && ("dpkg-status".equals(it.key)
                        || "pacman-local".equals(it.key) || "dpkg-bins".equals(it.key))) {
                    return true;
                }
            }
            return false;
        }

        public boolean hasFail() {
            for (Item it : items) {
                if (it.level == FAIL) {
                    return true;
                }
            }
            return false;
        }

        public boolean hasWarn() {
            for (Item it : items) {
                if (it.level == WARN) {
                    return true;
                }
            }
            return false;
        }

        public int failCount() {
            int n = 0;
            for (Item it : items) {
                if (it.level == FAIL) {
                    n++;
                }
            }
            return n;
        }

        public int warnCount() {
            int n = 0;
            for (Item it : items) {
                if (it.level == WARN) {
                    n++;
                }
            }
            return n;
        }

        public String summary() {
            if (hasFail()) {
                return "异常（失败 " + failCount() + " 项，告警 " + warnCount() + " 项）";
            }
            return hasWarn() ? "可用（告警 " + warnCount() + " 项）" : "正常";
        }

        public String toText() {
            StringBuilder sb = new StringBuilder();
            sb.append(isApt ? "包管理器：apt / dpkg\n" : "包管理器：pacman\n");
            for (Item it : items) {
                sb.append(it.line()).append('\n');
            }
            if (!missingBinaries.isEmpty()) {
                sb.append("已安装但二进制缺失：\n");
                for (String s : missingBinaries) {
                    sb.append("  - ").append(s).append('\n');
                }
            }
            return sb.toString();
        }
    }

    /** apt 系必须存在的核心包：.list 存在即视为已安装，再核对其二进制文件 */
    private static final String[] APT_CORE_PKGS = {
            "bash", "coreutils", "dash", "dpkg", "apt", "libc-bin", "tar", "gzip",
            "xterm", "xfwm4", "xfdesktop4", "xfce4-panel", "xfce4-session",
            "tigervnc-standalone-server", "python3", "python3-minimal"
    };
    private static final String[] APT_BIN_DIRS = {"/usr/bin/", "/bin/", "/usr/sbin/", "/sbin/"};

    private PackageManagerCheck() {
    }

    public static Result check(Context c, OsFlavor flavor) {
        Result r = new Result();
        r.flavorId = flavor.id;
        r.isApt = flavor.isApt();
        File rootfs = Config.rootfsDir(c, flavor);
        if (!rootfs.isDirectory()) {
            r.items.add(new Item("rootfs", "rootfs 目录", FAIL, "不存在"));
            return r;
        }
        if (r.isApt) {
            checkApt(rootfs, r);
        } else {
            checkPacman(rootfs, r);
        }
        // 1.35.0（INS-004）：两套包管理器的锁都要检查，且必须区分「残留」与「被进程持有」
        checkLocks(rootfs, r);
        buildAdvice(r);
        return r;
    }

    /** 结果项是否属于「安装完成必须无失败」的核心项 */
    public static boolean isBlocking(String key) {
        return "rootfs".equals(key) || "dpkg-status".equals(key)
                || "pacman-local".equals(key) || "dpkg-bins".equals(key);
    }

    private static void checkLocks(File rootfs, Result r) {
        String[] paths = r.isApt ? APT_LOCKS : PACMAN_LOCKS;
        for (String p : paths) {
            if (new File(rootfs, p).exists()) {
                r.lockPaths.add(p);
            }
        }
        boolean any = !r.lockPaths.isEmpty();
        // 1.35.0-r1（INS-004-01）：只按目标系统的包管理器判定，不混入另一套发行版的进程
        boolean busy = PackageProcesses.busyFor(r.isApt ? "apt" : "pacman");
        r.lockHeldByProcess = any && busy;
        r.lockState = !any ? NONE : (busy ? HELD : STALE);
        String pm = r.isApt ? "dpkg / apt" : "pacman";
        String detail;
        if (!any) {
            detail = "未发现锁文件（检查 " + paths.length + " 个位置）";
        } else if (r.lockHeldByProcess) {
            detail = "存在 " + r.lockPaths + "，且检测到包管理进程在运行（HELD，不可清理）";
        } else {
            detail = "存在 " + r.lockPaths + "，但无包管理进程（STALE，可由安全修复处理）";
        }
        r.items.add(new Item("pkg-lock", pm + " 锁文件", any ? WARN : OK, detail));
    }

    /** 汇总恢复建议：不同失败原因给不同动作，不直接执行任何修改 */
    private static void buildAdvice(Result r) {
        if (HELD.equals(r.lockState)) {
            r.advice.add("等待正在运行的包管理进程结束；db.lck / dpkg 锁当前被持有，不要手工删除");
        } else if (STALE.equals(r.lockState)) {
            if (r.isApt) {
                r.advice.add("确认无 apt/dpkg 进程后执行：dpkg --configure -a（App 安全修复会自动尝试）");
            } else {
                r.advice.add("确认无 pacman 进程后由 App 安全修复清理 /var/lib/pacman/db.lck");
            }
        }
        if (!r.dpkgBadStatus.isEmpty()) {
            r.advice.add("存在 " + r.dpkgBadStatus.size() + " 个 dpkg 异常条目，可在「打开终端」执行：dpkg --configure -a");
        }
        if (!r.missingBinaries.isEmpty()) {
            r.advice.add("核心包二进制缺失，建议在首页重装当前系统（dpkg 数据库与实际文件不一致）");
        }
        if (!r.isApt && r.pacmanLocalCount == 0) {
            r.advice.add("pacman 本地数据库为空，可在「打开终端」执行：pacman -Syy，或重装该系统");
        }
        if (r.partFiles > 0) {
            r.advice.add("存在 " + r.partFiles + " 个 .part 残留下载，确认无 pacman 进程后可清理");
        }
    }

    // ---------------------------------------------------------------- apt

    private static void checkApt(File rootfs, Result r) {
        File status = new File(rootfs, "var/lib/dpkg/status");
        if (!status.exists()) {
            r.items.add(new Item("dpkg-status", "dpkg 数据库", FAIL, "var/lib/dpkg/status 缺失"));
            return;
        }
        int installed = 0;
        int halfConf = 0;
        int unpacked = 0;
        int otherBad = 0;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(status), "UTF-8"), 16384);
            String line;
            String pkg = null;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Package:")) {
                    pkg = line.substring("Package:".length()).trim();
                } else if (line.startsWith("Status:")) {
                    String st = line.substring("Status:".length()).trim();
                    if (st.contains("install ok installed")) {
                        installed++;
                    } else if (st.endsWith("half-configured")) {
                        halfConf++;
                        if (r.dpkgBadStatus.size() < 20) {
                            r.dpkgBadStatus.add((pkg == null ? "?" : pkg) + ": " + st);
                        }
                    } else if (st.endsWith("unpacked") || st.endsWith("half-installed")
                            || st.endsWith("triggers-awaited") || st.endsWith("triggers-pending")) {
                        unpacked++;
                        if (r.dpkgBadStatus.size() < 20) {
                            r.dpkgBadStatus.add((pkg == null ? "?" : pkg) + ": " + st);
                        }
                    } else if (!st.contains(" ok ")) {
                        otherBad++;
                        if (r.dpkgBadStatus.size() < 20) {
                            r.dpkgBadStatus.add((pkg == null ? "?" : pkg) + ": " + st);
                        }
                    }
                }
            }
        } catch (Exception e) {
            r.items.add(new Item("dpkg-status", "dpkg 数据库", FAIL, "读取失败：" + e.getMessage()));
            return;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Exception ignored) {
                }
            }
        }

        int bad = halfConf + unpacked + otherBad;
        r.items.add(new Item("dpkg-status", "dpkg 包状态",
                bad == 0 ? OK : (halfConf > 0 ? FAIL : WARN),
                bad == 0 ? "共 " + installed + " 个已安装包，无半配置/待修复条目"
                        : "共 " + installed + " 个已安装包；半配置 " + halfConf + "、未完成解包 " + unpacked
                        + (otherBad > 0 ? "、其它异常 " + otherBad : "")));

        // 「已安装但二进制缺失」：只看核心包，避免全量 stat 几千个包
        int checked = 0;
        int missingPkgs = 0;
        for (String pkg : APT_CORE_PKGS) {
            File list = new File(rootfs, "var/lib/dpkg/info/" + pkg + ".list");
            if (!list.exists()) {
                continue;
            }
            checked++;
            String missing = firstMissingBin(rootfs, list);
            if (missing != null) {
                missingPkgs++;
                r.missingBinaries.add(pkg + ": " + missing);
            }
        }
        if (checked == 0) {
            r.items.add(new Item("dpkg-bins", "核心包二进制", WARN, "未找到任何核心包的 .list（dpkg 信息目录不完整）"));
        } else if (missingPkgs == 0) {
            r.items.add(new Item("dpkg-bins", "核心包二进制", OK, "核对 " + checked + " 个核心包，二进制齐全"));
        } else {
            r.items.add(new Item("dpkg-bins", "核心包二进制", FAIL,
                    "dpkg 记录已安装但文件缺失：" + missingPkgs + " 个包（" + firstOf(r.missingBinaries) + " 等）"));
        }
    }

    /** 读 .list 里属于 4 个 bin 目录的条目，返回第一个在 rootfs 中不存在（含符号链接）的路径 */
    private static String firstMissingBin(File rootfs, File list) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(list), "UTF-8"));
            String line;
            int probed = 0;
            while ((line = br.readLine()) != null) {
                String p = line.trim();
                if (p.isEmpty()) {
                    continue;
                }
                boolean bin = false;
                for (String d : APT_BIN_DIRS) {
                    if (p.startsWith(d)) {
                        bin = true;
                        break;
                    }
                }
                if (!bin) {
                    continue;
                }
                probed++;
                if (probed > 80) {
                    break; // 单包最多看 80 个可执行文件，控制耗时
                }
                if (!existsInRootfs(rootfs, p)) {
                    return p;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * rootfs 内路径存在性：符号链接本身存在即算存在。
     * 因为 Ubuntu 里很多可执行文件是绝对路径的 alternatives 链接（/usr/bin/awk -> /etc/alternatives/awk），
     * 在 Android 上用 File.exists() 会按宿主机的 / 去解析而误判缺失。
     */
    private static boolean existsInRootfs(File rootfs, String absPath) {
        String rel = absPath.startsWith("/") ? absPath.substring(1) : absPath;
        File f = new File(rootfs, rel);
        if (f.exists()) {
            return true;
        }
        try {
            String target = Os.readlink(f.getAbsolutePath());
            return target != null && !target.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- pacman

    private static void checkPacman(File rootfs, Result r) {
        File local = new File(rootfs, "var/lib/pacman/local");
        String[] entries = local.isDirectory() ? local.list() : null;
        r.pacmanLocalCount = entries == null ? 0 : entries.length;
        r.items.add(new Item("pacman-local", "pacman 本地数据库",
                r.pacmanLocalCount > 0 ? OK : FAIL,
                r.pacmanLocalCount > 0 ? r.pacmanLocalCount + " 个已安装包"
                        : "var/lib/pacman/local 为空或缺失"));

        // 1.35.0（INS-004）：锁状态统一由 checkLocks() 判定并产出 pkg-lock 项，这里只保留布尔字段
        r.pacmanLock = new File(rootfs, "var/lib/pacman/db.lck").exists();

        File cache = new File(rootfs, "var/cache/pacman/pkg");
        File[] fs = cache.isDirectory() ? cache.listFiles() : null;
        int parts = 0;
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().endsWith(".part")) {
                    parts++;
                }
            }
        }
        r.partFiles = parts;
        r.items.add(new Item("pacman-part", "pacman 残留下载", parts == 0 ? OK : WARN,
                parts == 0 ? "无 .part 文件" : parts + " 个 .part 文件（中断的包下载残留）"));

        File sync = new File(rootfs, "var/lib/pacman/sync");
        File[] sf = sync.isDirectory() ? sync.listFiles() : null;
        int dbs = 0;
        if (sf != null) {
            for (File f : sf) {
                if (f.getName().endsWith(".db")) {
                    dbs++;
                }
            }
        }
        r.items.add(new Item("pacman-sync", "pacman 同步数据库", dbs > 0 ? OK : WARN,
                dbs > 0 ? dbs + " 个 .db" : "尚未同步（首次 pacman -Sy 前属正常）"));
    }

    private static String firstOf(List<String> list) {
        return list.isEmpty() ? "" : list.get(0);
    }
}
