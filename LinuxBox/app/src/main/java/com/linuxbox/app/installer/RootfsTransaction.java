package com.linuxbox.app.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.StatFs;
import android.system.Os;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 1.35.0（INS-001）：Rootfs 清理失败保护与安装事务。
 *
 * 解决 1.34.0 的隐患：prepareRootfsDir 在删除失败时允许「在旧目录上继续覆盖解压」，
 * 一旦旧 rootfs 有条目删不掉，新旧文件会混合成不可用的 Linux 系统。
 *
 * 约束（全部强制）：
 *   1. 删除前校验目标路径：只能是 files/linux/sys/<合法 flavorId>，且不能是符号链接；
 *   2. 删除后复检目录确实清空，任一残留立即抛 {@link CleanupException} 中止安装；
 *   3. 解压/配置先落在 sysDir 下的临时 stage 目录，旧 rootfs 先 rename 到 backup，
 *      确认新系统完整、旧 backup 清理干净后才原子提交；任一步失败按 Journal 回滚；
 *   4. 递归删除只在本系统 rootfs 或本次事务目录内部进行，逐层 canonical 校验，
 *      绝不跟随符号链接，绝不删除 sysDir 本身或其它系统目录。
 */
public final class RootfsTransaction {

    /** 清理失败（含路径非法、残留未清空）时抛出，安装主流程必须中止 */
    public static final class CleanupException extends IOException {
        public final int failedCount;
        public final String targetPath;

        CleanupException(String message, int failedCount, String targetPath) {
            super(message);
            this.failedCount = failedCount;
            this.targetPath = targetPath;
        }
    }

    /** 本次安装事务的三个路径，全部位于 Config.sysDir(c) 下 */
    public static final class Tx {
        public final String name;
        public final File dir;
        public final File stage;
        public final File backup;

        Tx(String name, File dir) {
            this.name = name;
            this.dir = dir;
            this.stage = new File(dir, "stage");
            this.backup = new File(dir, "backup");
        }

        public String toText() {
            return "tx=" + name + " stage=" + stage.getName() + " backup=" + backup.exists();
        }
    }

    private static final String TX_PREFIX = ".install-tx-";
    /** 排障钩子：模拟「有条目删不掉」，完全不执行真实删除，零破坏；测完必须删除 */
    private static final String PREF_DEBUG_FAIL_CLEANUP = "debug_fail_rootfs_cleanup";
    /** 排障钩子：启动时在隔离沙盒里跑一遍路径守卫 / 清空复检 / 事务回滚自检；测完必须删除 */
    private static final String PREF_DEBUG_SELFTEST = "debug_ins001_selftest";

    private RootfsTransaction() {
    }

    // ---------------------------------------------------------------- 路径守卫

    /** 校验 rootfs 目标路径：只能是 sysDir/<已知 flavorId>，且不是符号链接 */
    public static void assertSafeRootfs(Context c, OsFlavor flavor, File target) throws IOException {
        assertSafeRootfs(Config.sysDir(c), flavor, target);
    }

    /** 与上下文无关的路径守卫（供隔离自检复用同一套判定逻辑） */
    public static void assertSafeRootfs(File sys, OsFlavor flavor, File target) throws IOException {
        if (sys == null || flavor == null || flavor.id == null || OsFlavor.byId(flavor.id) == null) {
            throw new CleanupException("拒绝清理未知系统目录（flavor 非法）", -1,
                    target == null ? "" : target.getAbsolutePath());
        }
        File expected = new File(sys, flavor.id);
        if (target == null || !expected.getAbsolutePath().equals(target.getAbsolutePath())) {
            throw new CleanupException("拒绝清理 rootfs 之外的路径：" + safePath(target), -1, safePath(target));
        }
        try {
            String sysCanon = sys.getCanonicalPath();
            String targetCanon = target.getCanonicalPath();
            String expectedCanon = expected.getCanonicalPath();
            File parent = target.getCanonicalFile().getParentFile();
            if (parent == null || !sysCanon.equals(parent.getCanonicalPath())
                    || !expectedCanon.equals(targetCanon)) {
                throw new CleanupException("拒绝清理越界或符号链接指向的目标：" + targetCanon, -1, targetCanon);
            }
            if (isSymlink(target)) {
                throw new CleanupException("拒绝清理符号链接目录：" + targetCanon, -1, targetCanon);
            }
            if (target.exists() && !target.isDirectory()) {
                throw new CleanupException("系统目录位置被同名文件占用：" + targetCanon, -1, targetCanon);
            }
        } catch (CleanupException e) {
            throw e;
        } catch (Exception e) {
            throw new CleanupException("无法校验目标路径：" + safePath(target) + "（" + e.getMessage() + "）",
                    -1, safePath(target));
        }
    }

    /** 校验事务目录或其 stage/backup 子目录：必须在 sysDir/.install-tx-<flavorId>-* 之内 */
    private static void assertSafeTxDir(Context c, OsFlavor flavor, File dir) throws IOException {
        assertSafeTxDir(Config.sysDir(c), flavor, dir);
    }

    private static void assertSafeTxDir(File sys, OsFlavor flavor, File dir) throws IOException {
        if (flavor == null || dir == null) {
            throw new CleanupException("拒绝清理无效事务目录", -1, "");
        }
        String prefix = TX_PREFIX + flavor.id + "-";
        try {
            String sysCanon = sys.getCanonicalPath();
            String dirCanon = dir.getCanonicalPath();
            File cur = dir.getCanonicalFile();
            boolean matched = false;
            for (int depth = 0; depth < 4 && cur != null; depth++) {
                if (isSymlink(cur)) {
                    throw new CleanupException("拒绝清理符号链接目录：" + dirCanon, -1, dirCanon);
                }
                if (cur.getName().startsWith(prefix)) {
                    File parent = cur.getParentFile();
                    if (parent != null && sysCanon.equals(parent.getCanonicalPath())) {
                        matched = true;
                        break;
                    }
                }
                cur = cur.getParentFile();
            }
            if (!matched) {
                throw new CleanupException("拒绝清理事务目录之外的路径：" + dirCanon, -1, dirCanon);
            }
        } catch (CleanupException e) {
            throw e;
        } catch (Exception e) {
            throw new CleanupException("无法校验事务目录：" + safePath(dir), -1, safePath(dir));
        }
    }

    /** 当前 flavor 的事务目录名前缀 */
    public static String txPrefix(OsFlavor flavor) {
        return TX_PREFIX + flavor.id + "-";
    }

    // ---------------------------------------------------------------- 事务创建 / 清理

    /** 在 sysDir 下创建唯一事务目录，不触碰任何已有 rootfs */
    public static Tx begin(Context c, OsFlavor flavor, String session) throws IOException {
        assertSafeRootfs(c, flavor, Config.rootfsDir(c, flavor));
        File sys = Config.sysDir(c);
        if (!sys.exists() && !sys.mkdirs() && !sys.isDirectory()) {
            throw new IOException("无法创建系统目录：" + sys);
        }
        String cleanSession = session == null ? "s" : session.replaceAll("[^A-Za-z0-9_-]", "");
        if (cleanSession.length() > 40) {
            cleanSession = cleanSession.substring(0, 40);
        }
        if (cleanSession.isEmpty()) {
            cleanSession = "s";
        }
        File dir = new File(sys, TX_PREFIX + flavor.id + "-" + cleanSession);
        int n = 1;
        while (dir.exists()) {
            dir = new File(sys, TX_PREFIX + flavor.id + "-" + cleanSession + "-" + n++);
        }
        if (!dir.mkdirs()) {
            throw new IOException("无法创建安装事务目录：" + dir);
        }
        Tx tx = new Tx(dir.getName(), dir);
        if (!tx.stage.mkdirs()) {
            throw new IOException("无法创建解压临时目录：" + tx.stage);
        }
        log(c, flavor, "begin " + tx.toText());
        return tx;
    }

    /**
     * 严格清理 rootfs 或本事务目录：删除前校验路径，删除后复检确实清空。
     * 有任一残留（含排障钩子模拟的残留）立即抛 {@link CleanupException}，绝不继续覆盖解压。
     */
    public static void cleanOrThrow(Context c, OsFlavor flavor, File dir, String what) throws IOException {
        cleanOrThrow(c, Config.sysDir(c), flavor, dir, what, debugFailCleanup(c));
    }

    /** 与上下文无关的清理守卫（供隔离自检复用） */
    public static void cleanOrThrow(Context c, File sys, OsFlavor flavor, File dir,
                                    String what, boolean debugFail) throws IOException {
        if (dir == null || !dir.exists()) {
            return;
        }
        boolean isTx = isTxPath(dir);
        if (isTx) {
            assertSafeTxDir(sys, flavor, dir);
        } else {
            assertSafeRootfs(sys, flavor, dir);
        }
        // 删除操作只允许在已通过守卫的目录内部进行，canonical 前缀逐层校验

        int failed;
        if (debugFail) {
            // 排障钩子：跳过一切真实删除，仅模拟「1 个条目删不掉」，绝不触碰真实 rootfs
            log(c, flavor, "debugFailCleanup=1: skip deletion, simulate 1 undeletable entry at " + dir);
            failed = 1;
        } else {
            failed = deleteGuarded(dir, dir);
        }

        // 成功时目录已被整目录删除（不存在即为清空）；仍存在则必须逐项复检
        boolean stillThere = dir.exists() || isSymlink(dir);
        List<String> leftovers = debugFail
                ? java.util.Collections.singletonList(".lb-cleanup-probe(debug)")
                : (stillThere ? listLeftovers(dir) : java.util.Collections.<String>emptyList());
        if (failed > 0 || stillThere) {
            String sample = leftovers.isEmpty() ? "(目录本身无法删除)" : leftovers.toString();
            String msg = what + "：仍有 " + Math.max(failed, leftovers.size()) + " 个条目未能删除"
                    + "（残留：" + sample + "）"
                    + "\n  目录：" + dir.getAbsolutePath()
                    + "\n  可写：" + dir.canWrite() + "  可用空间：" + humanFree(dir)
                    + "\n  为防新旧系统文件混合，已中止安装；请重启平板或清理占用后重试"
                    + "（安装记录已保存，下次会按 Journal 恢复）。";
            log(c, flavor, "CLEANUP_FAILED " + what + " failed=" + failed
                    + " leftovers=" + sample + " path=" + dir.getAbsolutePath());
            throw new CleanupException(msg, Math.max(failed, leftovers.size()), dir.getAbsolutePath());
        }
        log(c, flavor, "cleaned OK " + dir.getName() + " (" + what + ")");
    }

    /** 只清理本次安装事务（stage/backup 及空壳目录）；返回 true 表示事务目录已完全清除 */
    public static boolean finishTx(Context c, OsFlavor flavor, Tx tx) {
        if (tx == null || tx.dir == null || !tx.dir.exists()) {
            return true;
        }
        try {
            assertSafeTxDir(c, flavor, tx.dir);
            List<String> leftovers = listLeftovers(tx.dir);
            if (leftovers.isEmpty()) {
                //noinspection ResultOfMethodCallIgnored
                tx.dir.delete();
                log(c, flavor, "finish " + tx.name);
                return !tx.dir.exists();
            }
            int failed = deleteGuarded(tx.dir, tx.dir);
            if (failed > 0 || !listLeftovers(tx.dir).isEmpty()) {
                log(c, flavor, "! tx leftover not removable: " + tx.name
                        + " leftovers=" + listLeftovers(tx.dir));
                return false;
            }
            log(c, flavor, "finish " + tx.name);
            return true;
        } catch (Exception e) {
            log(c, flavor, "! finish tx failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * 安装开始前按 Journal 与目录实际状态恢复/清理上次失败、中断留下的同系统事务目录。
     * 1.35.0-r1（INS-001-01）：backup 可能是唯一可恢复的旧 rootfs，绝不能一律当垃圾删除。
     * 只扫描 .install-tx-<flavorId>-*，绝不触碰其它系统目录；恢复失败中止本次安装。
     */
    public static void recoverLeftovers(Context c, OsFlavor flavor, String note) throws IOException {
        File sys = Config.sysDir(c);
        if (sys == null || !sys.isDirectory()) {
            return;
        }
        String prefix = txPrefix(flavor);
        File[] kids = sys.listFiles();
        if (kids == null) {
            return;
        }
        List<File> stale = new ArrayList<File>();
        for (File k : kids) {
            if (k != null && k.getName().startsWith(prefix)) {
                stale.add(k);
            }
        }
        if (stale.isEmpty()) {
            return;
        }
        File rootfs = Config.rootfsDir(c, flavor);
        InstallJournal.Snapshot js = InstallJournal.read(c);
        // 只有 Journal 明确 DONE 且无事务名，才认定新系统已完整收尾，backup 属于可清理残留
        boolean verified = js != null && js.stage == InstallStage.DONE && js.tx.isEmpty();
        log(c, flavor, "recovery: found " + stale.size() + " stale install tx (" + note
                + ") verified=" + verified);
        for (File d : stale) {
            assertSafeTxDir(c, flavor, d);
            File backup = new File(d, "backup");
            if (backup.isDirectory()) {
                if (!rootfs.exists()) {
                    // 旧 rootfs 已移入 backup 后崩溃：backup 是唯一可恢复的旧系统
                    if (!backup.renameTo(rootfs)) {
                        throw new IOException("无法从事务备份恢复旧 rootfs，已中止安装（旧系统保留在 "
                                + backup.getAbsolutePath() + "，请勿删除）");
                    }
                    log(c, flavor, "recovery: restored old rootfs from " + d.getName() + "/backup");
                } else if (verified) {
                    cleanOrThrow(c, flavor, backup, "已验证安装的旧 rootfs 备份清理");
                } else {
                    // 新 rootfs 已提交但未确认自检通过：先移走未验证系统，再恢复旧系统
                    File unverified = new File(d, "unverified");
                    if (unverified.exists()) {
                        cleanOrThrow(c, flavor, unverified, "未验证系统残留清理");
                    }
                    if (!rootfs.renameTo(unverified)) {
                        throw new IOException("无法移走未自检的新 rootfs，已中止安装（保留旧系统备份）："
                                + rootfs.getAbsolutePath());
                    }
                    if (!backup.renameTo(rootfs)) {
                        throw new IOException("无法恢复旧 rootfs，已中止安装（未验证系统保留在 "
                                + unverified.getAbsolutePath() + "，旧系统仍在 " + backup.getAbsolutePath() + "）");
                    }
                    log(c, flavor, "recovery: rolled back unverified rootfs, restored " + d.getName() + "/backup");
                }
            }
            cleanOrThrow(c, flavor, d, "安装事务残留清理");
        }
    }

    /**
     * 递归删除，只处理 allowedRoot 子树内部条目；遇到符号链接只删链接本身，不跟随。
     * @return 未能删除的条目数
     */
    public static int deleteGuarded(File f, File allowedRoot) {
        if (f == null || allowedRoot == null) {
            return 0;
        }
        String rootCanon;
        try {
            rootCanon = allowedRoot.getCanonicalPath();
        } catch (Exception e) {
            return 1;
        }
        return deleteInternal(f, rootCanon);
    }

    private static int deleteInternal(File f, String rootCanon) {
        if (f == null) {
            return 0;
        }
        boolean link = isSymlink(f);
        try {
            // 符号链接只用「自身路径」做边界校验，不跟随目标（rootfs 里绝对链接很常见）；
            // 删除时也只删链接本身，绝不触碰目标文件
            String canon;
            if (link) {
                File parent = f.getParentFile();
                canon = parent == null ? f.getPath()
                        : new File(parent.getCanonicalPath(), f.getName()).getPath();
            } else {
                canon = f.getCanonicalPath();
            }
            if (!canon.equals(rootCanon) && !canon.startsWith(rootCanon + File.separator)) {
                return 1;
            }
        } catch (Exception e) {
            return 1;
        }
        if (link) {
            return f.delete() ? 0 : 1;
        }
        int failed = 0;
        if (f.isDirectory()) {
            try {
                Os.chmod(f.getAbsolutePath(), 0700);
            } catch (Exception ignored) {
            }
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    failed += deleteInternal(k, rootCanon);
                }
            }
        } else {
            try {
                Os.chmod(f.getAbsolutePath(), 0600);
            } catch (Exception ignored) {
            }
        }
        if (f.exists() || isSymlink(f)) {
            if (!f.delete()) {
                failed++;
            }
        }
        return failed;
    }

    // ---------------------------------------------------------------- 辅助

    private static boolean isTxPath(File dir) {
        if (dir == null) {
            return false;
        }
        String n = dir.getName();
        return n.startsWith(TX_PREFIX) || "backup".equals(n) || "stage".equals(n)
                || "unverified".equals(n);
    }

    private static boolean debugFailCleanup(Context c) {
        try {
            SharedPreferences sp = c.getSharedPreferences("linuxbox", Context.MODE_PRIVATE);
            return sp.getBoolean(PREF_DEBUG_FAIL_CLEANUP, false);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isSymlink(File f) {
        try {
            Os.readlink(f.getAbsolutePath());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> listLeftovers(File dir) {
        List<String> out = new ArrayList<String>();
        if (dir == null || !dir.exists()) {
            return out;
        }
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (int i = 0; i < kids.length && out.size() < 5; i++) {
                out.add(kids[i].getName());
            }
        }
        if (out.isEmpty() && dir.isDirectory()) {
            out.add("(空目录本身)");
        }
        return out;
    }

    private static String humanFree(File dir) {
        try {
            return (new StatFs(dir.getAbsolutePath()).getAvailableBytes() / (1024 * 1024)) + " MB";
        } catch (Exception e) {
            return "未知";
        }
    }

    private static String safePath(File f) {
        try {
            return f == null ? "(null)" : f.getCanonicalPath();
        } catch (Exception e) {
            return f == null ? "(null)" : f.getAbsolutePath();
        }
    }

    // ---------------------------------------------------------------- 隔离沙盒自检（排障钩子）

    /**
     * 1.35.0（INS-001）：在 Config.tmpDir 下的隔离沙盒里跑一遍守卫 / 清空复检 / 事务回滚，
     * 不触碰任何真实 rootfs。仅当 debug_ins001_selftest=1 时由 InstallRecovery.onAppStart 触发，
     * 结果写 files/linux/logs/rootfs-tx-selftest.txt。
     */
    public static void selfTest(Context c) {
        File report = new File(new File(Config.baseDir(c), "logs"), "rootfs-tx-selftest.txt");
        StringBuilder sb = new StringBuilder("INS-001 RootfsTransaction 隔离沙盒自检\n");
        File sandbox = new File(Config.tmpDir(c), "ins001-selftest");
        int pass = 0;
        int fail = 0;
        try {
            deleteGuarded(sandbox, sandbox);
            if (!sandbox.mkdirs()) {
                throw new IOException("无法创建沙盒目录");
            }
            File sys = new File(sandbox, "sys");
            File outside = new File(sandbox, "outside.txt");
            if (!sys.mkdirs()) {
                throw new IOException("无法创建沙盒 sys");
            }
            writeUtf8(outside, "outside-keep");
            File ubuntu = new File(sys, "ubuntu");

            // 1. 合法目标
            assertSafeRootfs(sys, OsFlavor.UBUNTU, ubuntu);
            sb.append("PASS safeRootfs\n");
            pass++;
            // 2. 越界到其它系统
            if (expectReject(sb, "rejectOtherFlavor",
                    new File(sys, "mint"), OsFlavor.UBUNTU, sys)) {
                pass++;
            } else {
                fail++;
            }
            // 3. 越界到 sys 本身
            if (expectReject(sb, "rejectSysDir", sys, OsFlavor.UBUNTU, sys)) {
                pass++;
            } else {
                fail++;
            }
            // 4. 符号链接伪装 rootfs
            Os.symlink(outside.getAbsolutePath(), ubuntu.getAbsolutePath());
            if (expectReject(sb, "rejectSymlink", ubuntu, OsFlavor.UBUNTU, sys)) {
                pass++;
            } else {
                fail++;
            }
            if (!ubuntu.delete()) {
                throw new IOException("无法删除沙盒符号链接");
            }
            if (!ubuntu.mkdirs()) {
                throw new IOException("无法重建沙盒 rootfs");
            }

            // 5. 只读目录 / 只读文件 / 指向外部的符号链接：必须清干净且不碰外部文件
            File roDir = new File(ubuntu, "ro-dir");
            roDir.mkdirs();
            writeUtf8(new File(roDir, "ro.txt"), "readonly");
            Os.chmod(new File(roDir, "ro.txt").getAbsolutePath(), 0444);
            Os.chmod(roDir.getAbsolutePath(), 0555);
            Os.symlink(outside.getAbsolutePath(), new File(ubuntu, "link-out").getAbsolutePath());
            cleanOrThrow(c, sys, OsFlavor.UBUNTU, ubuntu, "selftest-clean", false);
            if (!ubuntu.exists() && outside.isFile() && "outside-keep".equals(readUtf8(outside))) {
                sb.append("PASS cleanReadonlyAndSymlink\n");
                pass++;
            } else {
                sb.append("FAIL cleanReadonlyAndSymlink\n");
                fail++;
            }

            // 6. 模拟清理失败：抛异常且零删除
            if (!ubuntu.mkdirs()) {
                throw new IOException("无法重建沙盒 rootfs(2)");
            }
            File keep = new File(ubuntu, "keep.txt");
            writeUtf8(keep, "stay");
            boolean threw = false;
            try {
                cleanOrThrow(c, sys, OsFlavor.UBUNTU, ubuntu, "selftest-abort", true);
            } catch (CleanupException e) {
                threw = e.failedCount > 0;
            }
            if (threw && keep.isFile()) {
                sb.append("PASS cleanupFailureAbortsWithoutDelete\n");
                pass++;
            } else {
                sb.append("FAIL cleanupFailureAbortsWithoutDelete\n");
                fail++;
            }

            // 7. 事务备份 → 提交 → 回滚语义
            writeUtf8(keep, "old-system");
            File txDir = new File(sys, ".install-tx-ubuntu-selftest");
            Tx tx = new Tx(txDir.getName(), txDir);
            if (!tx.stage.mkdirs()) {
                throw new IOException("无法创建沙盒 stage");
            }
            writeUtf8(new File(tx.stage, "keep.txt"), "new-system");
            if (!ubuntu.renameTo(tx.backup) || !tx.stage.renameTo(ubuntu)) {
                throw new IOException("沙盒事务提交失败");
            }
            boolean rolledBack = ubuntu.renameTo(tx.stage) && tx.backup.renameTo(ubuntu);
            if (rolledBack && "old-system".equals(readUtf8(keep))
                    && "new-system".equals(readUtf8(new File(tx.stage, "keep.txt")))) {
                sb.append("PASS txCommitAndRollback\n");
                pass++;
            } else {
                sb.append("FAIL txCommitAndRollback\n");
                fail++;
            }
            cleanOrThrow(c, sys, OsFlavor.UBUNTU, txDir, "selftest-tx", false);
        } catch (Exception e) {
            sb.append("FAIL exception: ").append(e.getMessage()).append('\n');
            fail++;
        } finally {
            deleteGuarded(sandbox, sandbox);
            sb.append("结果：PASS=").append(pass).append(" FAIL=").append(fail).append('\n');
            writeReport(report, sb.toString());
            log(c, OsFlavor.UBUNTU, "selftest PASS=" + pass + " FAIL=" + fail
                    + " report=" + report.getAbsolutePath());
        }
    }

    private static boolean expectReject(StringBuilder sb, String name, File target,
                                        OsFlavor flavor, File sys) {
        try {
            assertSafeRootfs(sys, flavor, target);
            sb.append("FAIL ").append(name).append(" (未被拒绝)\n");
            return false;
        } catch (CleanupException e) {
            sb.append("PASS ").append(name).append(" (").append(e.getMessage()).append(")\n");
            return true;
        } catch (IOException e) {
            sb.append("FAIL ").append(name).append(" (异常类型不符)\n");
            return false;
        }
    }

    private static void writeUtf8(File f, String s) throws IOException {
        FileOutputStream os = new FileOutputStream(f, false);
        os.write(s.getBytes("UTF-8"));
        os.close();
    }

    private static String readUtf8(File f) throws IOException {
        java.io.FileInputStream is = new java.io.FileInputStream(f);
        byte[] buf = new byte[128];
        int n = is.read(buf);
        is.close();
        return n < 0 ? "" : new String(buf, 0, n, "UTF-8");
    }

    private static void writeReport(File f, String text) {
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
            writeUtf8(f, text);
        } catch (Exception ignored) {
        }
    }

    private static void log(Context c, OsFlavor flavor, String line) {
        try {
            RuntimeLog.write(c, null, "install", "[rootfs-tx][" + flavor.id + "] " + line);
        } catch (Exception ignored) {
        }
    }
}
