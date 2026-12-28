package com.linuxbox.app.runtime;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.DesktopService;
import com.linuxbox.app.OsFlavor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;

/**
 * 1.34.0（P3 / LG-006）：健康检查 —— 不只查文件存在，还查进程、端口、会话重复与包管理器状态。
 *
 * 检测清单（对应蓝图 P3）：
 *   1. rootfs 是否存在、结构是否完整（bash / os-release）
 *   2. VNC 进程与 5901 端口
 *   3. XFCE 会话关键进程（xfwm4 / xfdesktop / dock / 顶栏）
 *   4. DNS 配置（/etc/resolv.conf）
 *   5. 包管理器状态（dpkg half-configured / pacman db.lck / .part）
 *   6. 桌面启动脚本存在且可执行
 *   7. 是否存在重复桌面进程 / 重复桌面会话
 *
 * 1.35.0（RT-004）：在细项之外额外产出 Runtime / Display / Desktop 三层结论（{@link RuntimeLayers}），
 * 供 RuntimeManager 把全局运行状态与实际系统状态同步；本类自身仍只读检测，不直接修改状态。
 *
 * 只读检测，不修改任何状态，可在任意线程调用。
 *
 * 注意：Android 的 ps 会把僵尸进程打成 "[xfwm4] [xfwm4]"，它们不占内存、不会再干活，
 * 统计「活进程」时必须跳过带方括号的行，否则每次都会误报「重复组件」。
 */
public final class RuntimeHealthChecker {

    private RuntimeHealthChecker() {
    }

    public static HealthReport check(Context c) {
        // 1.35.0-r1（RT-004-01）：心跳优先检查「当前实际运行」的发行版，而非首页新选中的系统
        OsFlavor running = OsFlavor.byId(Config.runningFlavor());
        return check(c, running != null ? running : Config.flavor());
    }

    public static HealthReport check(Context c, OsFlavor flavor) {
        HealthReport r = new HealthReport(flavor.id,
                Config.runningFlavor().isEmpty() ? "-" : Config.runningFlavor());
        File rootfs = Config.rootfsDir(c, flavor);

        // 1. rootfs 结构
        if (!rootfs.isDirectory()) {
            r.add("rootfs", "rootfs 目录", HealthItem.FAIL, rootfs.getAbsolutePath() + " 不存在");
            // 1.35.0-r1（RT-004-01）：rootfs 缺失也必须给出三层结论，不能留全 UNKNOWN 造成假 RUNNING
            String ps = listProcesses();
            boolean psOk = ps.length() > 0;
            boolean port = DesktopService.portOpen();
            int sessions = psOk ? countProotDesktopSessions(ps) : -1;
            int xProc = psOk ? countByName(ps, "Xtigervnc") + countByName(ps, "Xvnc") : -1;
            int xfwm = psOk ? countByName(ps, "xfwm4") : -1;
            int xfdesk = psOk ? countByName(ps, "xfdesktop") : -1;
            int dock = psOk ? countArgs(ps, "python3", "dock[.]py") : -1;
            int menubar = psOk ? countArgs(ps, "python3", "menubar[.]py") : -1;
            int panel = psOk ? countByName(ps, "xfce4-panel") : -1;
            r.layers = evaluateLayers(false, false, false, psOk, port, sessions,
                    xProc, xfwm, xfdesk, dock, menubar, panel);
            return r;
        }
        boolean bash = Config.existsInRootfs(rootfs, "usr/bin/bash")
                || Config.existsInRootfs(rootfs, "bin/bash");
        boolean release = new File(rootfs, "etc/os-release").exists();
        r.add("rootfs", "rootfs 结构", bash && release ? HealthItem.OK : HealthItem.FAIL,
                "bash=" + (bash ? "有" : "无") + " os-release=" + (release ? "有" : "无"));

        // 6. 桌面启动脚本
        File start = new File(rootfs, "root/start-desktop.sh");
        r.add("start-script", "桌面启动脚本", start.exists() && start.canExecute() ? HealthItem.OK : HealthItem.FAIL,
                start.exists() ? (start.canExecute() ? "存在且可执行" : "存在但不可执行") : "缺失");

        // 进程快照（只读，ps 输出按「NAME ARGS」解析）
        String ps = listProcesses();
        boolean psOk = ps.length() > 0;
        int xProc = psOk ? countByName(ps, "Xtigervnc") + countByName(ps, "Xvnc") : -1;
        int vncWrapper = psOk ? countArgs(ps, "perl", "vncserver") : -1;
        int xfwm = psOk ? countByName(ps, "xfwm4") : -1;
        int xfdesk = psOk ? countByName(ps, "xfdesktop") : -1;
        int panel = psOk ? countByName(ps, "xfce4-panel") : -1;
        int dock = psOk ? countArgs(ps, "python3", "dock[.]py") : -1;
        int menubar = psOk ? countArgs(ps, "python3", "menubar[.]py") : -1;
        int desktopSessions = psOk ? countProotDesktopSessions(ps) : -1;
        int pacman = psOk ? countByName(ps, "pacman") : -1;
        int zombies = psOk ? countZombies(ps) : -1;

        // 2. VNC 端口与进程（RT-006：端口可连 + 进程存在一起判定）
        boolean port = DesktopService.portOpen();
        if (!port) {
            r.add("vnc-port", "VNC 端口 5901", xProc > 0 ? HealthItem.FAIL : HealthItem.WARN,
                    xProc > 0 ? "X/VNC 进程在但端口连不上" : "未监听（桌面未启动）");
        } else {
            r.add("vnc-port", "VNC 端口 5901", HealthItem.OK, "可连接");
            if (xProc == 1) {
                r.add("vnc-proc", "X/VNC 进程", HealthItem.OK,
                        "1 个" + (vncWrapper > 0 ? "（含 vncserver 包装进程 " + vncWrapper + " 个）" : ""));
            } else if (xProc > 1) {
                r.add("vnc-proc", "X/VNC 进程", HealthItem.FAIL, "重复：" + xProc + " 个");
            } else {
                r.add("vnc-proc", "X/VNC 进程", HealthItem.FAIL, "端口在监听但查不到 Xtigervnc/Xvnc 进程");
            }
        }

        // 3. XFCE / Dock / 顶栏进程（启动后组件是陆续起来的，缺一个只算告警；重复才算失败）
        if (!psOk) {
            r.add("proc-scan", "进程扫描", HealthItem.WARN, "无法执行 ps，跳过进程判定");
        } else if (port) {
            String xfceDetail = "xfwm4=" + xfwm + " xfdesktop=" + xfdesk;
            if (xfwm == 1 && xfdesk == 1) {
                r.add("xfce", "XFCE 会话进程", HealthItem.OK, xfceDetail);
            } else if (xfwm > 1 || xfdesk > 1) {
                r.add("xfce", "XFCE 会话进程", HealthItem.FAIL, "重复：" + xfceDetail);
            } else {
                r.add("xfce", "XFCE 会话进程", HealthItem.WARN, xfceDetail + "（可能仍在启动或已被看门狗拉起）");
            }
            String dockDetail = "dock.py=" + dock + " menubar.py=" + menubar;
            if (dock == 1 && menubar == 1) {
                r.add("dock-shell", "Dock / 顶栏", HealthItem.OK, dockDetail);
            } else if (dock > 1 || menubar > 1) {
                r.add("dock-shell", "Dock / 顶栏", HealthItem.FAIL, "重复：" + dockDetail);
            } else {
                r.add("dock-shell", "Dock / 顶栏", HealthItem.WARN, dockDetail + "（未运行）");
            }
        }

        // 7. 重复组件 / 重复会话
        boolean dup = xProc > 1 || xfwm > 1 || xfdesk > 1 || dock > 1 || menubar > 1;
        if (psOk && dup) {
            r.add("duplicate", "重复桌面组件", HealthItem.FAIL,
                    "vnc=" + xProc + " xfwm4=" + xfwm + " xfdesktop=" + xfdesk
                            + " dock=" + dock + " menubar=" + menubar);
        } else if (psOk && port) {
            r.add("duplicate", "重复桌面组件", HealthItem.OK, "无重复");
        }
        if (psOk) {
            r.add("sessions", "proot 桌面会话", desktopSessions <= 1 ? HealthItem.OK : HealthItem.WARN,
                    desktopSessions + " 个 start-desktop.sh 会话"
                            + (desktopSessions > 1 ? "（存在残留会话）" : ""));
        }
        if (psOk) {
            r.add("zombies", "僵尸进程", zombies > 20 ? HealthItem.WARN : HealthItem.OK,
                    zombies <= 0 ? "无" : zombies + " 个（proot 已知现象，不占内存）");
        }

        // 4. 几何是否和当前期望一致（正在跑的时候才有意义）
        if (port) {
            String have = readSmall(new File(rootfs, "root/.config/linuxbox/geom"));
            have = have == null ? "" : have.trim();
            String want = Config.geometryForScreen(c);
            if (have.isEmpty()) {
                r.add("geometry", "桌面分辨率", HealthItem.WARN, "geom 文件缺失");
            } else {
                r.add("geometry", "桌面分辨率", want.equals(have) ? HealthItem.OK : HealthItem.WARN,
                        "实际 " + have + "，期望 " + want);
            }
        }

        // 4. DNS
        File resolv = new File(rootfs, "etc/resolv.conf");
        String rv = resolv.exists() ? readSmall(resolv) : null;
        int ns = 0;
        if (rv != null) {
            for (String ln : rv.split("\n")) {
                if (ln.trim().startsWith("nameserver")) {
                    ns++;
                }
            }
        }
        r.add("dns", "DNS 配置", ns > 0 ? HealthItem.OK : HealthItem.WARN,
                ns > 0 ? ns + " 个 nameserver" : "resolv.conf 无 nameserver");

        // 5. 包管理器状态
        if (flavor.isApt()) {
            File status = new File(rootfs, "var/lib/dpkg/status");
            if (!status.exists()) {
                r.add("pkg", "dpkg 数据库", HealthItem.FAIL, "var/lib/dpkg/status 缺失");
            } else {
                int bad = countDpkgProblem(status);
                r.add("pkg", "dpkg 包状态", bad == 0 ? HealthItem.OK : HealthItem.WARN,
                        bad == 0 ? "无半配置/待修复条目" : bad + " 个包处于半配置/待修复状态");
            }
        } else {
            File lock = new File(rootfs, "var/lib/pacman/db.lck");
            int parts = countParts(new File(rootfs, "var/cache/pacman/pkg"));
            if (lock.exists() && pacman <= 0) {
                r.add("pkg-lock", "pacman 数据库锁", HealthItem.WARN,
                        "存在 db.lck 但无 pacman 进程（可安全清理）");
            } else {
                r.add("pkg-lock", "pacman 数据库锁", HealthItem.OK,
                        lock.exists() ? "有 pacman 正在运行" : "无残留锁");
            }
            r.add("pkg-part", "pacman 残留下载", parts == 0 ? HealthItem.OK : HealthItem.WARN,
                    parts == 0 ? "无 .part 文件" : parts + " 个 .part 文件");
        }

        // 1.35.0（RT-004）：三层结论 —— Runtime / Display / Desktop
        r.layers = evaluateLayers(bash, release, start.exists() && start.canExecute(),
                psOk, port, desktopSessions, xProc, xfwm, xfdesk, dock, menubar, panel);
        return r;
    }

    /**
     * 基于同一次 ps 采样推导三层状态，避免重复扫描进程造成不一致。
     * 桌面 OK 基线按真机 1.34/1.35 实测：xfwm4=1 + dock=1 + menubar=1（xfdesktop / panel 为可选组件）。
     */
    static RuntimeLayers evaluateLayers(boolean bash, boolean release, boolean startOk,
                                        boolean psOk, boolean port, int desktopSessions,
                                        int xProc, int xfwm, int xfdesk, int dock,
                                        int menubar, int panel) {
        String base = "bash=" + (bash ? "有" : "无") + " os-release=" + (release ? "有" : "无")
                + " 启动脚本=" + (startOk ? "可执行" : "异常");

        LayerGrade runtimeGrade;
        String runtimeDetail;
        if (!bash || !release || !startOk) {
            runtimeGrade = LayerGrade.FAILED;
            runtimeDetail = base + "（rootfs/初始化不完整）";
        } else if (!psOk) {
            runtimeGrade = LayerGrade.UNKNOWN;
            runtimeDetail = base + "，ps 不可用";
        } else if (desktopSessions <= 0) {
            runtimeGrade = LayerGrade.FAILED;
            runtimeDetail = base + "，proot 桌面会话=0";
        } else if (desktopSessions > 1) {
            runtimeGrade = LayerGrade.DEGRADED;
            runtimeDetail = base + "，proot 桌面会话=" + desktopSessions + "（重复）";
        } else {
            runtimeGrade = LayerGrade.OK;
            runtimeDetail = base + "，proot 桌面会话=1";
        }

        LayerGrade displayGrade;
        String displayDetail = "5901=" + (port ? "OPEN" : "CLOSED") + " X/VNC=" + xProc;
        if (!psOk) {
            displayGrade = port ? LayerGrade.DEGRADED : LayerGrade.UNKNOWN;
            displayDetail += "，ps 不可用";
        } else if (port && xProc == 1) {
            displayGrade = LayerGrade.OK;
        } else if (!port && xProc <= 0) {
            displayGrade = LayerGrade.FAILED;
        } else {
            displayGrade = LayerGrade.DEGRADED;
            if (port) {
                displayDetail += "（端口在但无 X/VNC 进程）";
            } else if (xProc > 1) {
                displayDetail += "（X/VNC 重复）";
            } else {
                displayDetail += "（X/VNC 进程在但端口连不上）";
            }
        }

        LayerGrade desktopGrade;
        String desktopDetail = "xfwm4=" + xfwm + " xfdesktop=" + xfdesk
                + " dock=" + dock + " menubar=" + menubar + " panel=" + panel;
        if (!psOk) {
            desktopGrade = port ? LayerGrade.DEGRADED : LayerGrade.UNKNOWN;
            desktopDetail += "，ps 不可用";
        } else if (xfwm > 1 || xfdesk > 1 || dock > 1 || menubar > 1) {
            desktopGrade = LayerGrade.FAILED;
            desktopDetail += "（桌面组件重复）";
        } else if (!port || xfwm <= 0) {
            desktopGrade = LayerGrade.FAILED;
            desktopDetail += "（窗口管理器缺失 / 显示未就绪）";
        } else if (dock == 1 && menubar == 1) {
            desktopGrade = LayerGrade.OK;
            desktopDetail += "（XFCE + Dock + 顶栏到位）";
        } else {
            desktopGrade = LayerGrade.DEGRADED;
            desktopDetail += "（Dock / 顶栏未完全到位）";
        }

        return new RuntimeLayers(runtimeGrade, runtimeDetail,
                displayGrade, displayDetail, desktopGrade, desktopDetail);
    }

    /** 执行一次健康检查并写入 files/linux/logs/health.txt + runtime.log */
    public static HealthReport checkAndLog(Context c) {
        HealthReport r = check(c);
        RuntimeLog.writeReport(c, "health.txt", r.toText());
        RuntimeLog.write(c, Config.runningFlavor().isEmpty() ? "-" : Config.runningFlavor(),
                "health", r.summary());
        return r;
    }

    // ---------------------------------------------------------------- 工具

    /** ps -A -o NAME,ARGS 的原始输出；失败返回空串（1.34.0 起供 installer 包复用） */
    public static String listProcesses() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "PATH=/system/bin:/system/xbin; export PATH; ps -A -o NAME,ARGS 2>/dev/null"});
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            br.close();
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 跳过 ps 表头、本命令自身 shell 与僵尸行（"[name] ..."） */
    private static boolean usableLine(String t) {
        if (t.isEmpty() || t.startsWith("NAME") || t.startsWith("[")) {
            return false;
        }
        return !t.contains("system/bin/sh") && !t.contains("ps -A -o NAME");
    }

    /** 统计进程名（第一列）完全等于 name 的活进程数 */
    static int countByName(String ps, String name) {
        int n = 0;
        for (String ln : ps.split("\n")) {
            String t = ln.trim();
            if (!usableLine(t)) {
                continue;
            }
            int sp = t.indexOf(' ');
            String nm = sp < 0 ? t : t.substring(0, sp);
            if (nm.equals(name)) {
                n++;
            }
        }
        return n;
    }

    /** 统计进程名等于 name 且参数匹配 argsRegex 的活进程数 */
    static int countArgs(String ps, String name, String argsRegex) {
        java.util.regex.Pattern pat = java.util.regex.Pattern.compile(argsRegex);
        int n = 0;
        for (String ln : ps.split("\n")) {
            String t = ln.trim();
            if (!usableLine(t)) {
                continue;
            }
            int sp = t.indexOf(' ');
            if (sp < 0) {
                continue;
            }
            String nm = t.substring(0, sp);
            String args = t.substring(sp + 1);
            if (nm.equals(name) && pat.matcher(args).find()) {
                n++;
            }
        }
        return n;
    }

    /** 统计带 start-desktop.sh 的 proot 会话（只看 proot 进程，内部 shell 子进程不重复算） */
    static int countProotDesktopSessions(String ps) {
        int n = 0;
        for (String ln : ps.split("\n")) {
            String t = ln.trim();
            if (!usableLine(t)) {
                continue;
            }
            int sp = t.indexOf(' ');
            if (sp < 0) {
                continue;
            }
            String nm = t.substring(0, sp);
            if (nm.equals("proot") && t.contains("start-desktop.sh")) {
                n++;
            }
        }
        return n;
    }

    static int countZombies(String ps) {
        int n = 0;
        for (String ln : ps.split("\n")) {
            if (ln.trim().startsWith("[")) {
                n++;
            }
        }
        return n;
    }

    private static int countDpkgProblem(File status) {
        int bad = 0;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(status), "UTF-8"), 8192);
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Status:") && !line.contains("install ok installed")) {
                    bad++;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Exception ignored) {
                }
            }
        }
        return bad;
    }

    private static int countParts(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            return 0;
        }
        int n = 0;
        for (File f : fs) {
            if (f.getName().endsWith(".part")) {
                n++;
            }
        }
        return n;
    }

    private static String readSmall(File f) {
        if (f == null || !f.exists() || f.length() > 8192) {
            return null;
        }
        FileInputStream in = null;
        try {
            byte[] buf = new byte[(int) f.length()];
            in = new FileInputStream(f);
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) {
                    break;
                }
                off += r;
            }
            return new String(buf, 0, off, "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
