package com.linuxbox.app;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.system.Os;

import com.linuxbox.app.diagnostics.LogCenter;
import com.linuxbox.app.distro.DistroAdapters;
import com.linuxbox.app.installer.InstallDiagnostics;
import com.linuxbox.app.installer.InstallJournal;
import com.linuxbox.app.installer.InstallRecovery;
import com.linuxbox.app.installer.InstallStage;
import com.linuxbox.app.installer.InstallStageLog;
import com.linuxbox.app.installer.PackageFailure;
import com.linuxbox.app.installer.PackageManagerCheck;
import com.linuxbox.app.installer.RootfsTransaction;
import com.linuxbox.app.installer.SystemIntegrity;
import com.linuxbox.app.runtime.RuntimeLog;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;

/**
 * 安装器：释放运行时 → 下载 rootfs → 解压 → 配置国内源 → 自检。
 */
public class Installer {

    public interface Callback {
        void log(String line);

        void progress(int percent, String status);

        void done(boolean ok, String message);
    }

    private final Context app;
    private final Callback cb;
    private PowerManager.WakeLock wakeLock;
    /** 1.34.0（LG-003）：本次安装/装软件会话号，installer.log 与 shell.log 都用它关联 */
    private String logSession = "-";

    public Installer(Context ctx, Callback cb) {
        this.app = ctx.getApplicationContext();
        this.cb = cb;
    }

    public void start(final boolean force) {
        start(Config.flavor(), force);
    }

    /** 安装（或切换）指定系统。切换时旧的 rootfs 会被清掉再解压新系统。 */
    public void start(final OsFlavor target, final boolean force) {
        // 1.35.0（INS-002）：上次安装中断时，恢复必须使用 Journal 记录的发行版，
        // 不能沿用首页当前选择，否则会把未完成事务的 A 系统残留与 B 系统镜像混在一起
        final OsFlavor flavor;
        OsFlavor recover = InstallRecovery.recoveryFlavor(app);
        InstallDiagnostics.info(app, "-", target.id, "start",
                "恢复决策：首页目标=" + target.id + "，Journal 发行版="
                        + (recover == null ? "-" : recover.id));
        if (recover != null && !recover.id.equals(target.id)) {
            flavor = recover;
            cb.log("! 检测到上次安装中断，按 Journal 恢复：" + recover.title()
                    + "（不使用首页当前选择的 " + target.name + "）");
            InstallDiagnostics.recovery(app, "-", recover.id, "start", true,
                    "按 Journal 记录的发行版恢复，忽略首页选择 " + target.id);
        } else {
            flavor = target;
        }
        // 目标系统成为"当前系统"，后续路径、源、桌面脚本都按它走
        Config.setFlavorId(flavor.id);
        Config.savePrefs(app);
        acquireWakeLock();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String msg = "";
                try {
                    if (!force && Config.isInstalled(app)) {
                        cb.log("已检测到已安装的 Linux 环境，跳过安装。");
                        ok = true;
                        msg = "已安装";
                        return;
                    }
                    install(flavor);
                    ok = true;
                    msg = flavor.name + " 安装完成";
                } catch (Exception e) {
                    msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    // 1.35.0（INS-002 / INS-005）：失败阶段、原始退出码与脱敏原因落盘
                    int rc = PackageFailure.exitCodeOf(msg);
                    InstallJournal.stageFailed(app, rc, msg);
                    String failedStage = InstallStageLog.interruptedStage(app, logSession);
                    InstallDiagnostics.failure(app, logSession, flavor.id,
                            failedStage.isEmpty() ? "-" : failedStage, rc, 0, msg);
                    // 1.34.0（IN-001）：把失败阶段与原因写进安装状态文件，下次启动能识别
                    InstallJournal.finish(app, false, msg);
                    cb.log("");
                    cb.log("✗ 安装失败：" + msg);
                    cb.log("  可尝试：切换下载镜像后重试；安装过程需要稳定网络。");
                    cb.log("  提示：本安装包仅支持 arm64 设备（绝大多数安卓平板）。");
                    cb.log("  安装日志可长按复制，方便把问题反馈出来。");
                } finally {
                    if (!ok) {
                        cb.progress(0, "安装失败");
                    }
                    cb.done(ok, msg);
                    releaseWakeLock();
                }
            }
        }, "linuxbox-install").start();
    }

    private void install(OsFlavor flavor) throws Exception {
        long t0 = System.currentTimeMillis();
        resetLogFile();
        log("======================================");
        log(" 掌上Linux · 安装 " + flavor.title() + "（" + flavor.desktop + "）");
        log(" 架构：" + Build.SUPPORTED_ABIS[0] + "   Android " + Build.VERSION.RELEASE);
        log("======================================");

        // 1.35.0（INS-001）：按 Journal 先清理上次失败/中断留下的同系统事务，再登记本次
        InstallJournal.Snapshot prev = InstallJournal.read(app);
        if (prev != null && !prev.tx.isEmpty()) {
            log("! 按 Journal 检测到未完成的安装事务：" + prev.tx + "（" + prev.flavorId + " / " + prev.stage + "）");
        }
        try {
            RootfsTransaction.recoverLeftovers(app, flavor,
                    prev == null ? "无 Journal" : prev.stage + "/" + prev.tx);
            InstallDiagnostics.recovery(app, "-", flavor.id, "start", true,
                    "按 Journal 检查并清理未完成事务：" + (prev == null ? "-" : prev.tx));
        } catch (Exception e) {
            InstallDiagnostics.recovery(app, "-", flavor.id, "start", false,
                    "未完成事务清理失败：" + InstallDiagnostics.redact(e.getMessage()));
            throw e;
        }

        // 1.34.0（IN-001 / IN-003）：先读上一次的安装状态，再登记本次
        // 1.35.0（INS-002）：在 begin 清空阶段轨迹之前，先算出上次「安全完成」可跳过的阶段
        final java.util.Set<String> skippable = InstallRecovery.skippableStages(app, flavor);
        InstallRecovery.Pending pending = InstallRecovery.inspect(app, flavor);
        InstallJournal.begin(app, flavor);
        InstallJournal.Snapshot js = InstallJournal.read(app);
        if (js != null && js.session != null && !js.session.isEmpty()) {
            logSession = js.session;
        }
        if (pending.state == InstallRecovery.State.INTERRUPTED) {
            log("! " + pending.summary);
            if (!pending.plan.isEmpty()) {
                log("  → 恢复策略：" + pending.plan);
            }
        } else if (pending.state == InstallRecovery.State.FAILED) {
            log("上次安装记录：" + pending.summary);
            if (!pending.plan.isEmpty()) {
                log("  → 本次策略：" + pending.plan);
            }
        }

        cb.progress(2, "检查设备");
        String abi = Build.SUPPORTED_ABIS[0];
        if (!abi.startsWith("arm64")) {
            throw new IOException("设备架构 " + abi + " 不受支持，本包面向 arm64 平板");
        }

        File base = Config.baseDir(app);
        if (!base.exists() && !base.mkdirs()) {
            throw new IOException("无法创建安装目录");
        }

        // 1. 运行时
        cb.progress(5, "释放 proot 运行时");
        log("[1/5] 释放内置 proot 运行时（离线，无需联网）");
        if (skippable.contains(InstallStage.PREPARE.id)) {
            log("  ↷ 上次「准备」阶段已安全完成且 proot 运行时仍在，本次跳过（不重复执行）");
            InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.PREPARE.id,
                    true, "跳过已安全完成的 prepare 阶段");
        } else {
            ensureRuntime();
        }
        InstallJournal.stage(app, InstallStage.PREPARE, "proot 运行时已释放");

        // 2. 下载 / 释放内置镜像
        cb.progress(8, "准备系统镜像");
        log("");
        log("[2/5] 准备 " + flavor.name + " 系统镜像");
        InstallJournal.stage(app, InstallStage.DOWNLOAD, "准备镜像 " + flavor.baseFile);
        File archive = Config.rootfsArchive(app, flavor);
        long expect = flavor.baseSize;
        // 1.35.0（INS-002）：产物可验证且上次阶段已安全完成时，不重复执行下载/释放镜像
        final boolean skipDownload = skippable.contains(InstallStage.DOWNLOAD.id);
        if (skipDownload) {
            log("  ↷ 上次「下载镜像」阶段已安全完成且镜像完整，本次跳过（不重复执行）");
            cb.progress(60, "镜像已就绪");
            InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.DOWNLOAD.id,
                    true, "跳过已安全完成的 download 阶段");
        }
        if (!skipDownload) {
        // 1.35.0-r1（INS-002-02）：重新写镜像前先作废旧完成标记
        //noinspection ResultOfMethodCallIgnored
        InstallRecovery.archiveStamp(archive).delete();
        if (flavor.bundledAsset != null && assetExists(flavor.bundledAsset)) {
            log("使用安装包内置的系统镜像（离线，无需联网）");
            if (archive.exists()) {
                //noinspection ResultOfMethodCallIgnored
                archive.delete();
            }
            copyAsset(flavor.bundledAsset, archive);
            InstallRecovery.markArchiveComplete(archive);
            log("✓ 内置镜像已释放：" + human(archive.length()));
            cb.progress(58, "内置镜像已就绪");
        } else {
            if (archive.exists()) {
                log("发现未完成的下载（" + human(archive.length()) + "），将尝试断点续传");
            }
            if (!archive.getParentFile().exists()) {
                archive.getParentFile().mkdirs();
            }
            // 也可以让电脑上的 Motrix / 浏览器下载，再拷到平板「下载」目录，App 直接导入
            String imported = tryImportFromDownloads(archive, flavor.baseFile);
            if (imported != null) {
                log("✓ 已从平板「下载」目录导入镜像：" + imported);
                cb.progress(58, "镜像已就绪");
            } else {
            HttpDownloader.download(archive, Config.orderedMirrors(flavor), new HttpDownloader.Listener() {
                @Override
                public void onLog(String line) {
                    log(line);
                }

                @Override
                public void onProgress(long downloaded, long total) {
                    int pct;
                    if (total > 0) {
                        pct = 8 + (int) (downloaded * 50 / total);
                    } else {
                        pct = 8;
                    }
                    String size = human(downloaded) + (total > 0 ? " / " + human(total) : "");
                    cb.progress(Math.min(pct, 58), "下载系统镜像 " + size);
                    if (total > 0 && downloaded >= total) {
                        log("✓ 镜像下载完成：" + size);
                    }
                }
            });
            }
        }
        // 只有内置释放 / 导入 / 下载（含 416 已完整）确实正常结束，才写完成标记
        InstallRecovery.markArchiveComplete(archive);
        } // if (!skipDownload) —— INS-002 跳过已完成阶段

        // 3. 解压
        // 1.34.0（IN-002）：三个来源（内置 / 已存在 / 下载导入）都收敛到这里统一校验完整性
        long got = archive.exists() ? archive.length() : 0;
        InstallJournal.archive(app, got, expect);
        if (got <= 0) {
            throw new IOException("系统镜像不存在或为空：" + archive.getName());
        }
        // 1.35.0-r1（INS-002-02）：完整性 = 完成标记 + 长度一致 + gzip 头 + 95% 下限
        if (!InstallRecovery.archiveComplete(archive, expect)) {
            throw new IOException("系统镜像未完成下载或完整性校验失败：" + human(got)
                    + " / 期望约 " + human(expect) + "，可重试（支持断点续传）或更换下载镜像");
        }
        cb.progress(60, "解压系统镜像");
        log("");
        log("[3/5] 解压系统镜像到私有目录（安装事务）");
        InstallJournal.stage(app, InstallStage.EXTRACT, "解压 " + archive.getName() + "（" + human(got) + "）");
        extractConfigureAndVerify(flavor, archive, got,
                js != null && js.session != null ? js.session : "");

        // 5.5 系统完整性检查（INS-002：安装完成必须执行，不允许跳过）
        InstallJournal.stage(app, InstallStage.VERIFY, "安装完成完整性检查");
        log("");
        log("[5.5/5] 系统完整性检查（安装完成必经）");
        long integrityStart = System.currentTimeMillis();
        SystemIntegrity.Report ir = SystemIntegrity.checkAndLog(app, flavor);
        log("  结论：" + ir.summary());
        StringBuilder blocking = new StringBuilder();
        for (int i = 0; i < ir.items.size(); i++) {
            PackageManagerCheck.Item it = ir.items.get(i);
            if (it.level != PackageManagerCheck.OK) {
                log("  " + it.line());
            }
            if (it.level == PackageManagerCheck.FAIL && PackageManagerCheck.isBlocking(it.key)) {
                blocking.append(it.key).append(' ');
            }
        }
        InstallDiagnostics.command(app, logSession, flavor.id, InstallStage.VERIFY.id,
                "integrity-check", blocking.length() == 0 ? 0 : 1,
                System.currentTimeMillis() - integrityStart, ir.summary());
        if (blocking.length() > 0) {
            throw new IOException("安装完整性检查未通过（" + ir.summary() + "，核心项："
                    + blocking.toString().trim() + "），详见 install-diagnostics.txt 与 integrity-"
                    + flavor.id + ".txt");
        }
        if (ir.pkg != null) {
            for (String advice : ir.pkg.advice) {
                log("  建议：" + advice);
            }
        }

        writeText(Config.installedFlag(app), "installed=" + System.currentTimeMillis() + "\narch=arm64\n");
        Config.writeDistroStamp(app, flavor);
        InstallJournal.finish(app, true, "安装完成 " + flavor.id);
        cb.progress(100, "安装完成");
        log("");
        log("✓ 全部完成，用时 " + ((System.currentTimeMillis() - t0) / 1000) + " 秒");
        log("  点击「打开终端」即可进入 " + flavor.name + " 命令行。");
        log("  提示：若安装大软件包时中断，可在平板开发者选项关闭后台进程限制。");
    }

    /**
     * 1.35.0（INS-001 / r1）：带清理守卫的安装事务。
     * 清理失败绝不覆盖解压；解压与配置先落临时 stage，旧 rootfs 移入 backup。
     * r1：旧 backup 必须保留到新 rootfs 容器自检通过之后才允许清理；自检失败/中断时
     * 先把新 rootfs 移入 stage 再恢复 backup，回滚未确认成功时 finally 不删 backup，
     * 下次安装由 recoverLeftovers 按 Journal 与目录实际状态恢复。
     */
    private void extractConfigureAndVerify(OsFlavor flavor, File archive, long got, String session) throws Exception {
        File rootfs = Config.rootfsDir(app, flavor);
        // 删除前检查目标路径：越界 / 符号链接 / 同名文件立即中止
        RootfsTransaction.assertSafeRootfs(app, flavor, rootfs);
        File base = Config.baseDir(app);
        long free = freeBytes(base);
        if (free >= 0 && free < 200L * 1024 * 1024) {
            throw new IOException("存储空间不足：当前可用 " + human(free)
                    + "，解压系统需要约 150MB，请清理后重试");
        }
        log("  目标目录：" + rootfs.getAbsolutePath());
        log("  可用空间：" + human(free));

        RootfsTransaction.Tx tx = RootfsTransaction.begin(app, flavor, session);
        InstallJournal.tx(app, tx.name);
        boolean hadOld = false;
        boolean committed = false;
        /** 1.35.0-r1：事务现场是否安全，决定 finally 能否删除 backup */
        boolean txSafe = true;
        try {
            // 旧 rootfs 整体 rename 到备份，保证失败可回滚，绝不边删边覆盖
            if (rootfs.exists()) {
                log("  旧系统目录先移入事务备份：" + tx.backup.getName());
                if (!rootfs.renameTo(tx.backup)) {
                    throw new IOException("旧系统目录无法移入事务备份，已中止安装（防新旧文件混合）：\n  "
                            + rootfs.getAbsolutePath() + "\n  请停止 Linux 会话或重启平板后重试");
                }
                hadOld = true;
            }

            // 解压到临时目录
            final int[] lastPct = {60};
            TarGzExtractor.Result r = TarGzExtractor.extract(archive, tx.stage, new TarGzExtractor.Listener() {
                @Override
                public void onLog(String line) {
                    log(line);
                }

                @Override
                public void onProgress(int count, String current) {
                    int pct = 60 + Math.min(30, count / 120);
                    if (pct != lastPct[0]) {
                        lastPct[0] = pct;
                        cb.progress(pct, "解压中 " + count + " 个条目");
                    }
                }
            });
            log("✓ 解压完成：文件 " + r.files + "，目录 " + r.dirs + "，链接 " + r.links
                    + (r.skipped > 0 ? "，跳过 " + r.skipped : "")
                    + (r.failedLinks > 0 ? "，链接失败 " + r.failedLinks : ""));
            if (!new File(tx.stage, "usr/bin/bash").exists() && !new File(tx.stage, "bin/bash").exists()) {
                throw new IOException("解压后未找到 bash，镜像可能损坏");
            }

            // 3.5 发行版差异：Ubuntu 26.04 需要把 glycin 图像栈换回经典 gdk-pixbuf
            if ("ubuntu".equals(flavor.id)) {
                log("");
                log("[3.5/5] 替换图像解码栈：glycin → 经典 gdk-pixbuf 2.42");
                applyClassicPixbuf(tx.stage);
            }
            applyWallpaper(tx.stage, flavor);

            // 配置（仍在临时目录）
            cb.progress(92, "配置系统");
            log("");
            log("[4/5] 写入国内软件源、DNS 与常用配置（" + flavor.pkg + "）");
            InstallJournal.stage(app, InstallStage.CONFIGURE, "写入软件源、DNS 与常用配置");
            configure(tx.stage, flavor);

            // 1.35.0-r1（INS-001-01）：旧 rootfs 备份必须保留到新系统容器自检通过之后。
            // 之前在提交前就清空 backup，自检失败时 rollbackTx 已无旧系统可恢复。
            // 原子提交（此时 tx.backup 仍是唯一可恢复的旧系统）
            if (!tx.stage.renameTo(rootfs)) {
                throw new IOException("安装事务提交失败：无法将临时目录改名为 " + rootfs.getAbsolutePath());
            }
            committed = true;
            log("  ✓ 安装事务已提交（旧系统仍在备份，待自检通过后清理）：" + tx.name);
            InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                    true, "安装事务提交成功：" + tx.name);

            // 自检（ProotShell 使用 Config.rootfsDir，此时指向正式 rootfs）
            cb.progress(97, "自检");
            log("");
            log("[5/5] 启动自检（自动匹配本机 proot 支持的启动选项）");
            InstallJournal.stage(app, InstallStage.VERIFY, "容器自检");
            boolean[][] combos = {{true, true}, {true, false}, {false, false}};
            boolean pass = false;
            for (boolean[] combo : combos) {
                Config.optKillOnExit = combo[0];
                Config.optLink2Symlink = combo[1];
                String tag = "kill-on-exit=" + combo[0] + ", link2symlink=" + combo[1];
                log("  尝试 " + tag);
                try {
                    long probeStart = System.currentTimeMillis();
                    String out = ProotShell.runForOutputLogged(app, logSession, "installer",
                            "echo LINUXBOX_OK; uname -m; cat /etc/os-release | head -2", 120000);
                    InstallDiagnostics.command(app, logSession, flavor.id, InstallStage.VERIFY.id,
                            "container-probe " + tag, out.contains("LINUXBOX_OK") ? 0 : 1,
                            System.currentTimeMillis() - probeStart, out);
                    if (out.contains("LINUXBOX_OK")) {
                        log(out.trim());
                        log("✓ 自检通过：" + tag);
                        pass = true;
                        break;
                    }
                    log("  未通过：" + out.trim().replace("\n", " | "));
                } catch (Exception e) {
                    log("  异常：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
                }
            }
            if (!pass) {
                throw new IOException("容器自检未通过（proot 无法启动），请把日志反馈给开发者");
            }
            // 1.35.0-r1（INS-001-01）：只有新系统通过容器自检，才允许删除旧系统备份。
            // 清理失败不回滚（新系统已验证可用），仅保留事务目录交下次 recoverLeftovers 处理。
            if (hadOld && tx.backup.exists()) {
                InstallJournal.stage(app, InstallStage.EXTRACT, "自检通过后清理旧 rootfs 备份并复检为空");
                log("  ✓ 自检通过，开始清理旧 rootfs 备份…");
                try {
                    RootfsTransaction.cleanOrThrow(app, flavor, tx.backup, "旧 rootfs 备份清理失败");
                } catch (Exception e) {
                    log("! 旧系统备份清理失败，已保留待下次恢复：" + tx.backup.getName()
                            + "（" + (e.getMessage() == null ? e.toString() : e.getMessage()) + "）");
                    InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                            false, "自检通过但旧备份清理失败，保留事务目录待下次恢复：" + tx.name);
                }
            }
            Config.savePrefs(app);
        } catch (Exception e) {
            // 1.35.0-r1（INS-001-01）：回滚未确认成功时，finally 不得删除 backup
            txSafe = rollbackTx(flavor, tx, committed, hadOld);
            throw e;
        } finally {
            if (!txSafe) {
                InstallJournal.tx(app, tx.name);
                log("! 事务回滚未完全成功，已保留事务目录与旧系统备份，记入 Journal 待恢复：" + tx.name);
                InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                        false, "事务回滚未完全成功，保留 backup：" + tx.name);
            } else {
            boolean cleaned = RootfsTransaction.finishTx(app, flavor, tx);
            if (cleaned && !tx.backup.exists() && !tx.stage.exists()) {
                InstallJournal.tx(app, "");
                InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                        true, "事务目录已清理干净：" + tx.name);
            } else {
                InstallJournal.tx(app, tx.name);
                log("! 事务目录尚未清理干净，已记入 Journal 供下次恢复：" + tx.name);
                InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                        false, "事务目录未清理干净，记入 Journal 待下次恢复：" + tx.name);
            }
            }
        }
    }

    /**
     * 事务失败回滚：优先把旧系统原位恢复，再清理临时解压目录。
     * @return 现场是否安全（true 才允许 finally 删除事务目录，false 必须保留 backup）
     */
    private boolean rollbackTx(OsFlavor flavor, RootfsTransaction.Tx tx, boolean committed, boolean hadOld) {
        boolean restored = false;
        try {
            File rootfs = Config.rootfsDir(app, flavor);
            if (committed && rootfs.exists() && tx.backup.exists()) {
                if (rootfs.renameTo(tx.stage) && tx.backup.renameTo(rootfs)) {
                    restored = true;
                    log("  ✓ 事务回滚：已恢复提交前的旧系统");
                } else {
                    log("  ! 事务回滚失败：新目录=" + rootfs + "，备份=" + tx.backup);
                }
            } else if (!committed && !hadOld) {
                restored = true; // 无旧系统可恢复，临时目录清掉即为干净状态
            } else if (!committed && hadOld && !rootfs.exists() && tx.backup.exists()) {
                if (tx.backup.renameTo(rootfs)) {
                    restored = true;
                    log("  ✓ 事务中止：旧系统已原位恢复，未受本次失败影响");
                } else {
                    log("  ! 旧系统恢复失败，备份保留在 " + tx.backup);
                }
            }
            if (tx.stage.exists()) {
                int failed = RootfsTransaction.deleteGuarded(tx.stage, tx.stage);
                if (failed > 0) {
                    log("  ! 临时解压目录未清理干净：" + tx.stage + "（残留 " + failed + " 项）");
                }
            }
        } catch (Exception e) {
            log("  ! 事务回滚异常：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            InstallDiagnostics.recovery(app, logSession, flavor.id, InstallStage.EXTRACT.id,
                    restored, restored ? "事务回滚完成，旧系统已恢复或现场干净"
                            : "事务回滚未完全成功，详见 install.log 与 install-diagnostics.txt");
        }
        return restored;
    }

    /**
     * 把 26.04 的 glycin 图像栈换成 24.04 的经典 gdk-pixbuf 2.42。
     * 同 soname（libgdk_pixbuf-2.0.so.0），GTK3 应用直接复用，不需要重装任何包；
     * glycin 每次解码都要 fork bwrap 沙箱，proot 里没有 namespace，沙箱必然失败，
     * 而 2.42 是进程内解码，proot 下完全正常。
     */
    private void applyClassicPixbuf(File rootfs) {
        try {
            File tmp = new File(Config.tmpDir(app), "gdk242.tar.gz");
            copyAsset(Config.GDK_ASSET, tmp);
            TarGzExtractor.Result r = TarGzExtractor.extract(tmp, rootfs, new TarGzExtractor.Listener() {
                @Override
                public void onLog(String line) {
                }

                @Override
                public void onProgress(int count, String currentPath) {
                }
            });
            File lib = new File(rootfs, "usr/lib/aarch64-linux-gnu");
            link(lib, "libgdk_pixbuf-2.0.so.0", "libgdk_pixbuf-2.0.so.0.4200.10");
            link(lib, "libjpeg.so.8", "libjpeg.so.8.2.2");
            tmp.delete();
            log("  ✓ gdk-pixbuf 2.42 核心 + 13 个经典 loader 已落地（文件 " + r.files + " 个）");
        } catch (Exception e) {
            log("  ! 图像栈替换失败：" + e.getMessage() + "（桌面图标可能显示为空白）");
        }
    }

    /** 在 dir 下把 name 重建为指向 target 的相对符号链接 */
    private void link(File dir, String name, String target) {
        File f = new File(dir, name);
        try {
            osDeleteLink(f);
            Os.symlink(target, f.getAbsolutePath());
        } catch (Exception e) {
            log("  ! 软链 " + name + " 失败：" + e.getMessage());
        }
    }

    private static void osDeleteLink(File f) {
        try {
            Os.readlink(f.getAbsolutePath());
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        } catch (Exception ignored) {
        }
    }

    /** 壁纸（按发行版配色）随包装进 rootfs，启动脚本会把它设为 xfdesktop 背景 */
    private void applyWallpaper(File rootfs, OsFlavor flavor) {
        try {
            File bg = new File(rootfs, "usr/share/backgrounds");
            if (!bg.exists()) {
                bg.mkdirs();
            }
            File out = new File(rootfs, "usr/share/backgrounds/linuxbox.jpg");
            if (assetExists(flavor.wallpaperAsset)) {
                copyAsset(flavor.wallpaperAsset, out);
                log("  ✓ 桌面壁纸已置入 " + Config.WALLPAPER_PATH + "（" + flavor.name + " 配色）");
            }
            // 1.15.2：竖屏壁纸同时放入，桌面按当前方向自己挑
            if (assetExists(flavor.wallpaperAssetPortrait())) {
                copyAsset(flavor.wallpaperAssetPortrait(),
                        new File(rootfs, "usr/share/backgrounds/linuxbox-p.jpg"));
            }
            // 强调色：桌面启动脚本读它写 GTK 配置，三个系统一眼能分出来
            writeText(new File(rootfs, "root/.config/linuxbox/accent"), flavor.accent + "\n");
        } catch (Exception e) {
            log("  ! 壁纸写入失败：" + e.getMessage());
        }
    }

    /** assets 里是否存在该文件 */
    private boolean assetExists(String asset) {
        if (asset == null) {
            return false;
        }
        try {
            String dir = "runtime";
            String name = asset.substring(asset.lastIndexOf('/') + 1);
            String[] list = app.getAssets().list(dir);
            if (list != null) {
                for (String n : list) {
                    if (name.equals(n)) {
                        return true;
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    /** 释放 assets 里的 proot 与依赖库，并赋予可执行权限 */
    private void ensureRuntime() throws IOException {
        File rt = Config.runtimeDir(app);
        if (!rt.exists() && !rt.mkdirs()) {
            throw new IOException("无法创建运行时目录");
        }
        for (String name : Config.RUNTIME_FILES) {
            File out = new File(rt, name);
            if (!out.exists() || out.length() == 0) {
                copyAsset("runtime/" + name, out);
            }
            try {
                Os.chmod(out.getAbsolutePath(), 0755);
            } catch (Exception e) {
                log("! 设置可执行权限失败：" + name + "（" + e.getMessage() + "）");
            }
            log("  · " + name + "  " + human(out.length()));
        }
        try {
            Os.chmod(rt.getAbsolutePath(), 0755);
        } catch (Exception ignored) {
        }
    }

    private void configure(File rootfs, OsFlavor flavor) throws IOException {
        // DNS / hosts：非关键项，写不进去也要继续（Arch 的软链曾让整个配置中断）
        try {
            writeText(new File(rootfs, "etc/resolv.conf"), Config.DNS_SERVERS);
        } catch (Exception e) {
            log("  ! resolv.conf 写入失败：" + e.getMessage());
            new File(rootfs, "run/systemd/resolve").mkdirs();
            try {
                writeText(new File(rootfs, "etc/resolv.conf"), Config.DNS_SERVERS);
            } catch (Exception ignored) {
            }
        }
        try {
            writeText(new File(rootfs, "etc/hosts"),
                    "127.0.0.1\tlocalhost\n127.0.1.1\tlinuxbox\n::1\tlocalhost ip6-localhost ip6-loopback\n");
        } catch (Exception e) {
            log("  ! hosts 写入失败：" + e.getMessage());
        }

        if (flavor.isApt()) {
            configureApt(rootfs, flavor);
        } else {
            configurePacman(rootfs, flavor);
        }
        // 1.35.0（INS-003）：校验适配器声明与真实写入一致，防止把 apt 处理套到 pacman 系统
        com.linuxbox.app.distro.DistroProfile prof = DistroAdapters.of(flavor).profile();
        if (prof.isApt() != flavor.isApt() || !prof.sourcesMatchManager()
                || !new File(rootfs, prof.sourcesConfig).exists()) {
            throw new IOException("发行版适配器与软件源配置不一致（" + flavor.id + " / "
                    + prof.packageManager + " / " + prof.sourcesConfig + "），已中止安装");
        }
        InstallDiagnostics.info(app, logSession, flavor.id, InstallStage.CONFIGURE.id,
                DistroAdapters.of(flavor).initFlow(app));

        // shell 环境
        String profile = "\n# ---- 掌上Linux ----\n"
                + "export LANG=C.UTF-8\n"
                + "export LC_ALL=C.UTF-8\n"
                + "export PS1='\\[\\e[32m\\]\\u@linuxbox\\[\\e[0m\\]:\\w\\$ '\n"
                + "alias ll='ls -alF'\n"
                + "alias la='ls -A'\n"
                + "cd /root 2>/dev/null\n";
        appendText(new File(rootfs, "root/.bashrc"), profile);
        File rootProfile = new File(rootfs, "root/.profile");
        if (!rootProfile.exists()) {
            writeText(rootProfile, "");
        }
        appendText(rootProfile, profile);
        File profileD = new File(rootfs, "etc/profile.d");
        if (!profileD.exists()) {
            profileD.mkdirs();
        }
        writeText(new File(profileD, "linuxbox.sh"),
                "export LANG=C.UTF-8\nexport LC_ALL=C.UTF-8\n");

        // 桌面安装脚本（按包管理器生成）
        File setup = new File(rootfs, "root/setup-desktop.sh");
        writeText(setup, desktopScriptFor(flavor));
        try {
            Os.chmod(setup.getAbsolutePath(), 0755);
        } catch (Exception ignored) {
        }

        // tmp 目录（/dev/shm 绑定需要）
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "proc").mkdirs();
        new File(rootfs, "sys").mkdirs();
        try {
            Os.chmod(new File(rootfs, "tmp").getAbsolutePath(), 01777);
        } catch (Exception ignored) {
        }

        // 包管理器运行所需目录
        new File(rootfs, "var/lib/apt/lists/partial").mkdirs();
        new File(rootfs, "var/cache/apt/archives/partial").mkdirs();
        new File(rootfs, "var/log/apt").mkdirs();
        new File(rootfs, "var/lib/pacman").mkdirs();
        new File(rootfs, "var/cache/pacman/pkg").mkdirs();
        new File(rootfs, "root").mkdirs();

        // 软件中心与 snap 兼容层（apt 系统才有意义）
        ensureAppLayer(app);

        // proot 里的 glibc 走不了 Android 的 DNS 代理，镜像域名时常解析失败
        // （报 Could not resolve host），这里用 App 自己的网络解析好写进 /etc/hosts
        ensureMirrorHosts(rootfs);

        log("  · " + (flavor.isApt()
                ? "/etc/apt/sources.list.d/ubuntu.sources → " + Config.APT_MIRRORS[0][1]
                : "/etc/pacman.d/mirrorlist → " + Config.PACMAN_MIRRORS[0][1]));
        log("  · /etc/resolv.conf → 223.5.5.5 / 119.29.29.29");
        log("  · /root/setup-desktop.sh（" + flavor.desktop + " 一键安装脚本）");
        log("  · /root/.config/linuxbox/accent → " + flavor.accent);
    }

    /** apt 系（Ubuntu / Mint）：ubuntu-ports + 版本代号 */
    private void configureApt(File rootfs, OsFlavor flavor) throws IOException {
        String primary = Config.APT_MIRRORS[0][1];
        String suite = flavor.aptSuite;
        StringBuilder sb = new StringBuilder();
        sb.append("Types: deb\n");
        sb.append("URIs: ").append(primary).append('\n');
        sb.append("Suites: ").append(suite).append(' ').append(suite).append("-updates ")
                .append(suite).append("-backports\n");
        sb.append("Components: main restricted universe multiverse\n");
        sb.append("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n\n");
        sb.append("Types: deb\n");
        sb.append("URIs: ").append(primary).append('\n');
        sb.append("Suites: ").append(suite).append("-security\n");
        sb.append("Components: main restricted universe multiverse\n");
        sb.append("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n");
        writeText(new File(rootfs, "etc/apt/sources.list.d/ubuntu.sources"), sb.toString());
        writeText(new File(rootfs, "etc/apt/sources.list"),
                "# 由 掌上Linux 接管，软件源见 /etc/apt/sources.list.d/ubuntu.sources\n");
        writeText(new File(rootfs, "etc/apt/apt.conf.d/99-linuxbox"),
                "APT::Sandbox::User \"root\";\n"
                        + "Acquire::http::Timeout \"30\";\n"
                        + "Acquire::https::Timeout \"30\";\n"
                        + "Acquire::Retries \"3\";\n"
                        + "DPkg::Options { \"--force-confdef\"; \"--force-confold\"; };\n");
    }

    /** pacman 系（CachyOS / Arch）：Arch Linux ARM 的国内源 */
    private void configurePacman(File rootfs, OsFlavor flavor) throws IOException {
        StringBuilder ml = new StringBuilder();
        ml.append("# 由 掌上Linux 接管（Arch Linux ARM 国内镜像）\n");
        for (String[] m : Config.PACMAN_MIRRORS) {
            ml.append("Server = ").append(m[1]).append("$arch/$repo\n");
        }
        writeText(new File(rootfs, "etc/pacman.d/mirrorlist"), ml.toString());

        File conf = new File(rootfs, "etc/pacman.conf");
        String base = conf.exists() ? readText(conf)
                : "[options]\nHoldPkg = pacman glibc\nArchitecture = auto\n";
        // Arch 官方 pacman.conf 里本来就有注释掉的 #DisableSandboxFilesystem/#DisableSandboxSyscalls，
        // 只判断"是否包含 DisableSandbox"会误判为已配置。而且光关文件/系统调用沙箱不够：
        // pacman 仍会切到沙箱用户 alpm，那个 uid 在 proot 里没有网络，下载全部 Connection timed out。
        // 所以三档一起关，只留 pacman 主进程跑。
        String patched = base
                .replaceFirst("(?m)^#\\s*DisableSandboxFilesystem", "DisableSandboxFilesystem")
                .replaceFirst("(?m)^#\\s*DisableSandboxSyscalls", "DisableSandboxSyscalls");
        if (!patched.matches("(?s).*\\nDisableSandbox\\n.*")) {
            patched = patched.replace("[options]", "[options]\nDisableSandbox\n");
        }
        if (!patched.equals(base)) {
            writeText(conf, patched);
        }
        dropKernelHooks(rootfs);
    }

    /**
     * proot 里没有内核，pacman 升级内核包时触发的 mkinitcpio 会卡在 kms 钩子上不动，
     * 整个 pacman 事务就停在那里（实测卡了 10 分钟以上）。
     * 删掉这几个 pacman 钩子，装/升级内核包时不再生成 initramfs。
     */
    private void dropKernelHooks(File rootfs) {
        File dir = new File(rootfs, "usr/share/libalpm/hooks");
        File[] list = dir.listFiles();
        if (list == null) {
            return;
        }
        for (File f : list) {
            String n = f.getName();
            if (n.endsWith(".hook") && n.contains("mkinitcpio")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /** 把镜像域名解析结果写进 rootfs 的 /etc/hosts：proot 里 DNS 不可靠时的兜底 */
    private void ensureMirrorHosts(File rootfs) {
        java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<>();
        for (OsFlavor f : OsFlavor.ALL) {
            for (String[] m : f.mirrors) {
                addHostOf(hosts, m[1]);
            }
        }
        for (String[] m : Config.APT_MIRRORS) {
            addHostOf(hosts, m[1]);
        }
        for (String[] m : Config.PACMAN_MIRRORS) {
            addHostOf(hosts, m[1]);
        }
        if (hosts.isEmpty()) {
            return;
        }
        File hostsFile = new File(rootfs, "etc/hosts");
        String cur = hostsFile.exists() ? readText(hostsFile) : "";
        StringBuilder add = new StringBuilder();
        for (String h : hosts) {
            String ip = resolveHost(h);
            if (ip == null) {
                continue;
            }
            if (cur.contains(" " + h) || cur.contains("\t" + h)) {
                continue;
            }
            add.append(ip).append(' ').append(h).append('\n');
        }
        if (add.length() == 0) {
            return;
        }
        try {
            appendText(hostsFile, add.toString());
        } catch (IOException ignored) {
        }
    }

    private static void addHostOf(java.util.LinkedHashSet<String> out, String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            String h = u.getHost();
            if (h != null && h.length() > 0 && !h.matches("[0-9.]+")) {
                out.add(h);
            }
        } catch (Exception ignored) {
        }
    }

    private static String resolveHost(String host) {
        try {
            java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
            for (java.net.InetAddress a : all) {
                if (a instanceof java.net.Inet4Address) {
                    return a.getHostAddress();
                }
            }
            return all.length > 0 ? all[0].getHostAddress() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** pacman.conf 里是否已有生效（未注释）的沙箱开关 */
    private static boolean hasActiveSandboxOff(String conf) {
        for (String line : conf.split("\n")) {
            String t = line.trim();
            if (t.startsWith("DisableSandbox")) {
                return true;
            }
        }
        return false;
    }

    private String readText(File f) {
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            in.close();
            return new String(buf, 0, off, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 按系统生成对应的桌面安装脚本 */
    private static String desktopScriptFor(OsFlavor flavor) {
        if ("cachy".equals(flavor.id)) {
            return CACHY_DESKTOP_SCRIPT;
        }
        if ("mint".equals(flavor.id)) {
            return MINT_DESKTOP_SCRIPT;
        }
        return DESKTOP_SCRIPT;
    }

    /** 安装图形桌面（XFCE + VNC），默认精简版（兼容旧调用） */
    public void startDesktop(final Callback callback) {
        startDesktop(callback, false);
    }

    /**
     * 安装图形桌面（XFCE + VNC）。
     * full=false：精简版，只装桌面核心（约 400 MB）；
     * full=true ：完整版，在核心之上追加浏览器 / 办公 / 图像 / 影音 / 输入法 / 开发工具，
     *             并联网装 VS Code（约 1.0–1.2 GB）。装法作为参数传给 /root/setup-desktop.sh。
     */
    public void startDesktop(final Callback callback, final boolean full) {
        acquireWakeLock();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String msg = "";
                try {
                    if (!Config.isInstalled(app)) {
                        throw new IOException("请先完成 Linux 安装");
                    }
                    logSession = RuntimeLog.newSessionId();
                    // 老系统（1.12 及以前装的）rootfs 里还是旧版 setup-desktop.sh，不认识 full/lite 参数，
                    // 这里先刷新一遍脚本与运行层
                    ensureAppLayer(app);
                    callback.log("=== 安装图形桌面 · " + (full ? "完整版" : "精简版") + "（XFCE + VNC"
                            + (full ? " + 常用软件 + VS Code" : "") + "），约需下载 "
                            + (full ? "1.0–1.3 GB" : "400 MB") + " ===");
                    callback.progress(5, full ? "安装桌面核心与常用软件" : "安装桌面核心");
                    final int[] lines = {0};
                    final long cmdStart = System.currentTimeMillis();
                    int code = ProotShell.runLogged(app, logSession, "installer",
                            "bash /root/setup-desktop.sh " + (full ? "full" : "lite"),
                            new ProotShell.LineListener() {
                                @Override
                                public void onLine(String line) {
                                    callback.log(line);
                                    lines[0]++;
                                    // apt/dpkg 没有稳定的百分比输出，用行数做粗略进度，至少不再一直停在 5%
                                    int pct = 5 + Math.min(90, lines[0] / 14);
                                    callback.progress(pct, "安装桌面组件");
                                }
                            });
                    InstallDiagnostics.command(app, logSession, Config.flavorId(), "desktop-setup",
                            "bash /root/setup-desktop.sh " + (full ? "full" : "lite"),
                            code, System.currentTimeMillis() - cmdStart, "输出见 installer.log");
                    if (code != 0) {
                        throw new IOException("脚本退出码 " + code);
                    }
                    boolean vscodeOk = true;
                    if (full) {
                        vscodeOk = installVscodeExtra(callback);
                    }
                    DistroAdapters.of(Config.flavor()).prepareDesktop(app);
                    Config.setDesktopMode(app, Config.flavor(),
                            full ? Config.DESKTOP_MODE_FULL : Config.DESKTOP_MODE_LITE);
                    ok = true;
                    if (full && !vscodeOk) {
                        msg = "图形桌面（完整版）安装完成，VS Code 未装上";
                        callback.log("");
                        callback.log("! 常用软件已装好，但 VS Code 没装上：不影响使用，可在软件商城 / 软件中心单独重试");
                    } else {
                        msg = full ? "图形桌面（完整版）安装完成" : "图形桌面（精简版）安装完成";
                        callback.log("");
                        callback.log("✓ " + msg + "，正在进入桌面…");
                    }
                    callback.progress(100, "完成");
                } catch (Exception e) {
                    msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    callback.log("✗ 桌面安装失败：" + msg);
                } finally {
                    callback.done(ok, msg);
                    releaseWakeLock();
                }
            }
        }, "linuxbox-desktop").start();
    }

    /** 完整版的最后一步：联网装 VS Code（约 340 MB）。失败只记日志，不算桌面安装失败 */
    private boolean installVscodeExtra(final Callback callback) {
        if (Config.vscodeInstalled(app, Config.flavor())) {
            callback.log(">>> VS Code 已装好，跳过");
            return true;
        }
        callback.log("");
        callback.log("=== 完整版附加：安装 VS Code（微软官方 linux-arm64 包，约 340 MB，含 Python 扩展）===");
        callback.progress(95, "安装 VS Code");
        final int[] n = {0};
        int code;
        try {
            code = ProotShell.runLogged(app, logSession, "installer", "bash /root/install-vscode.sh", new ProotShell.LineListener() {
                @Override
                public void onLine(String line) {
                    callback.log(line);
                    n[0]++;
                    callback.progress(95 + Math.min(4, n[0] / 12), "安装 VS Code");
                }
            });
        } catch (Exception e) {
            callback.log("! VS Code 安装器异常：" + e.getMessage());
            return false;
        }
        boolean here = Config.vscodeInstalled(app, Config.flavor());
        if (code != 0 || !here) {
            callback.log("! VS Code 安装器退出码 " + code + (here ? "" : "，/opt/vscode 未落地"));
            return false;
        }
        callback.log("✓ VS Code 已装好");
        return true;
    }

    /**
     * 1.35.0（INS-001）：首页「删除并重装」用的受守卫清理。
     * 校验目标路径、严格复检清空；失败立即抛异常中止，绝不允许继续覆盖解压。
     */
    public static void clearRootfsForReinstall(Context c, OsFlavor flavor) throws IOException {
        File rootfs = Config.rootfsDir(c, flavor);
        RootfsTransaction.assertSafeRootfs(c, flavor, rootfs);
        RootfsTransaction.cleanOrThrow(c, flavor, rootfs, "重装前 rootfs 清理");
    }

    private static long freeBytes(File path) {
        try {
            android.os.StatFs sf = new android.os.StatFs(path.getAbsolutePath());
            return sf.getAvailableBytes();
        } catch (Exception e) {
            return -1;
        }
    }

    /** 判断是否符号链接（readlink 成功即为链接） */
    private static boolean isSymlink(File f) {
        try {
            Os.readlink(f.getAbsolutePath());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 兼容旧调用：受守卫的递归删除（不跟随符号链接、逐层 canonical 校验） */
    public static int deleteRecursiveCount(File f) {
        return RootfsTransaction.deleteGuarded(f, f);
    }

    /** 兼容旧调用：受守卫的递归删除；新代码请使用 clearRootfsForReinstall */
    public static void deleteRecursive(File f) {
        deleteRecursiveCount(f);
    }

    /**
     * 从平板的「下载」目录导入镜像（配合电脑上的 Motrix / 浏览器下载）：
     * Motrix 在电脑上把 tar.gz 下完 → 拷到平板的 Download 目录 → App 直接复制进来，不再走网络。
     * 会找 Download 本身、Download/Motrix、Download/Downloads 三层。
     */
    private String tryImportFromDownloads(File archive, String baseFile) {
        try {
            File dl = new File("/storage/emulated/0/Download");
            File[] dirs = {dl, new File(dl, "Motrix"), new File(dl, "Downloads")};
            for (File d : dirs) {
                File src = new File(d, baseFile);
                if (!src.isFile() || src.length() < 10L * 1024 * 1024) {
                    continue;
                }
                if (archive.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    archive.delete();
                }
                File parent = archive.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                    return null;
                }
                java.io.InputStream in = new java.io.FileInputStream(src);
                java.io.FileOutputStream out = new java.io.FileOutputStream(archive);
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.close();
                in.close();
                return human(archive.length()) + "（自 " + src.getAbsolutePath() + "）";
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 供界面「导入本地镜像」调用：导入成功返回描述，失败返回 null */
    public String importFromDownload(OsFlavor flavor) {
        return tryImportFromDownloads(Config.rootfsArchive(app, flavor), flavor.baseFile);
    }

    private void copyAsset(String asset, File out) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建下载目录：" + parent);
        }
        InputStream is = app.getAssets().open(asset);
        FileOutputStream os = new FileOutputStream(out);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = is.read(buf)) > 0) {
            os.write(buf, 0, n);
        }
        os.close();
        is.close();
    }

    /** 是否为内置镜像版本（离线版 APK 的 assets 里带 rootfs 压缩包） */
    private boolean hasBundledRootfs() {
        try {
            String[] list = app.getAssets().list("runtime");
            if (list != null) {
                for (String n : list) {
                    if ("ubuntu-base.tar.gz".equals(n)) {
                        return true;
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private void writeText(File f, String content) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        // Arch 的 /etc/resolv.conf 是指向 /run/systemd/resolve/... 的软链，
        // 在 proot 里写不进去：换成实体文件，否则整个配置流程会中断
        if (isSymlink(f)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
        w.write(content);
        w.close();
    }

    private void appendText(File f, String content) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        Writer w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
        w.write(content);
        w.close();
    }

    private void log(String line) {
        cb.log(line);
        appendToLogFile(line);
        // 1.34.0（P3 / LG-001）：安装日志同时进入统一日志中心 installer.log
        LogCenter.installer(app, logSession, line);
    }

    /** 同时落一份到 files/linux/install.log：界面被回收或崩溃后还能查到失败原因 */
    private void appendToLogFile(String line) {
        try {
            File f = Config.logFile(app);
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            FileOutputStream os = new FileOutputStream(f, true);
            os.write((line + "\n").getBytes("UTF-8"));
            os.close();
        } catch (Exception ignored) {
        }
    }

    private void resetLogFile() {
        try {
            File f = Config.logFile(app);
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                //noinspection ResultOfMethodCallIgnored
                p.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        } catch (Exception ignored) {
        }
    }

    private static String human(long bytes) {
        if (bytes < 0) {
            return "未知";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "linuxbox:install");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(60 * 60 * 1000L);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    /**
     * xstartup：显式组装桌面。
     * Ubuntu 26.04 的 XFCE 4.20 在 proot + 无 systemd/dbus 的环境下，
     * 走 xfce4-session 会被它的会话监督逻辑直接杀掉（实测 xfwm4/xfdesktop/panel 全 DEAD），
     * 所以这里按依赖顺序亲手拉起：配置服务 → 窗口管理器 → 桌面 → 面板 → 终端。
     */
    private static final String XSTARTUP_SH =
            "#!/bin/sh\n"
                    + "unset SESSION_MANAGER\n"
                    + "export DISPLAY=:1\n"
                    // 26.04 的图标/图片加载器 glycin 默认在 bwrap 沙箱里解码，
                    // proot 里建不了命名空间 → loader 退出 → GTK 断言失败直接 abort
                    // （xfce4-panel / xfdesktop 就是这样静默死掉的）。
                    // 官方认可的关法就是这个固定字符串，写 1/true 都不生效
                    + "export GLYCIN_DISABLE_SANDBOX=i-know-the-risks\n"
                    // 1.15.0：Xft.dpi 必须等 X 起来之后再 merge，之前写在 start-desktop 里
                    // 会在 VNC 重启时丢掉（实测 xrdb 里一直是 96），于是所有应用按 96dpi 渲染
                    + "if [ -f /root/.Xresources ]; then\n"
                    + "  xrdb -merge /root/.Xresources >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    // 1.15.1：GDK 在这块屏上算出的 dpi 是 500（RandR 报 0mm），字会被放大 5 倍。
                    // 上一轮已算好真实缩放比存文件里，这里第一时间导出，后面起的每个 GTK 程序都吃这个值
                    + "if [ -f /root/.config/linuxbox/gdk-scale ]; then\n"
                    + "  GDK_DPI_SCALE=$(cat /root/.config/linuxbox/gdk-scale 2>/dev/null)\n"
                    + "  [ -n \"$GDK_DPI_SCALE\" ] && export GDK_DPI_SCALE\n"
                    + "fi\n"
                    + "if [ -x /usr/bin/xfconfd ]; then xfconfd >/tmp/xfconfd.log 2>&1 & fi\n"
                    + "sleep 1\n"
                    + "if [ -x /usr/bin/xfsettingsd ]; then xfsettingsd >/tmp/xfsettingsd.log 2>&1 & fi\n"
                    // 1.16.0：窗口管理器和桌面图标只由 start-desktop.sh 起（那边要先把 dpi/主题
                    // 落到 X 上再起）。这里再起一份就会变成两个 xfwm4 / 两个 xfdesktop：
                    // 两份壁纸、两套图标叠着画，内存也多占几十 MB（真机踩过）
                    + "sleep 1\n"
                    // macOS 风格 Dock 的半透明/圆角要靠合成器；xcompmgr 只有几十 KB，
                    // 软渲染下开销很小，比开 xfwm4 自带的合成器稳
                    + "if [ -x /usr/bin/xcompmgr ]; then\n"
                    + "  xcompmgr -c -r 12 -o 0.35 -l -10 -t -10 >/tmp/xcompmgr.log 2>&1 &\n"
                    + "  sleep 1\n"
                    + "fi\n"
                    // xfdesktop 的桌面图标一律通过 org.xfce.FileManager（Thunar 提供的文件管理器
                    // 服务）的 D-Bus 接口来“打开/运行”，它在启动那一刻就去建代理；如果 Thunar
                    // 守护还没起来占住这个名字，代理建不出来，之后点任何桌面图标都会弹
                    // 「无法运行 xxx／此功能需要有文件管理器服务存在」。所以必须先起守护再起桌面。
                    + "if [ -x /usr/bin/thunar ]; then\n"
                    + "  thunar --daemon >/tmp/thunar-daemon.log 2>&1 &\n"
                    + "  i=0\n"
                    + "  while [ $i -lt 12 ]; do\n"
                    + "    if command -v dbus-send >/dev/null 2>&1; then\n"
                    + "      dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus "
                    + "org.freedesktop.DBus.NameHasOwner string:org.xfce.FileManager 2>/dev/null "
                    + "| grep -q 'boolean true' && break\n"
                    + "    else\n"
                    + "      sleep 1; break\n"
                    + "    fi\n"
                    + "    sleep 0.5; i=$((i+1))\n"
                    + "  done\n"
                    + "  [ $i -ge 12 ] && echo '>>> 警告：Thunar 文件管理器服务未在 6 秒内就绪'\n"
                    + "fi\n"
                    // 1.16.0：桌面图标同样交给 start-desktop.sh（它还要写网格、定 64px 图标）
                    + "sleep 1\n"
                    // 1.15.1：macOS 观感不要开机就弹一个黑终端，也不要 XFCE 面板（底部交给自研 Dock，
                    // 面板会和 Dock 抢屏幕底部）。终端保留在 Dock / 桌面图标里，点开才有
                    + "exec sleep 100000000\n";

    /**
     * 桌面图标网格均衡（1.15.6）：xfdesktop 把图标行列记在 icons.screen0.yaml 里，
     * 图标一多就一路排到屏幕最底边（11 个正好贴底）。这里读回网格，按「视觉顺序」
     * 重新分列 —— 超过 8 个就均分成两列，上面留白，Dock 下方不再压着图标。
     */
    private static final String ICONGRID_PY =
            "import sys, os, math, re\n"
                    + "p = '/root/.config/xfce4/desktop/icons.screen0.yaml'\n"
                    + "if not os.path.exists(p):\n"
                    + "    raise SystemExit\n"
                    + "geom = sys.argv[1] if len(sys.argv) > 1 else ''\n"
                    + "gw = gh = 0\n"
                    + "m = re.match(r'^(\\d+)x(\\d+)$', geom)\n"
                    + "if m:\n"
                    + "    gw, gh = int(m.group(1)), int(m.group(2))\n"
                    + "lines = open(p, encoding='utf-8').read().split('\\n')\n"
                    + "items = []\n"
                    + "cur = None\n"
                    + "for i, l in enumerate(lines):\n"
                    + "    m = re.match(r'^(\\s*)\"(.*)\":\\s*$', l)\n"
                    + "    if m:\n"
                    + "        items.append([m.group(2), None, None, 0, 0])\n"
                    + "        cur = len(items) - 1\n"
                    + "        continue\n"
                    + "    if cur is None:\n"
                    + "        continue\n"
                    + "    mr = re.match(r'^(\\s*)row:\\s*(\\d+)\\s*$', l)\n"
                    + "    if mr:\n"
                    + "        items[cur][1] = i\n"
                    + "        items[cur][3] = int(mr.group(2))\n"
                    + "        continue\n"
                    + "    mc = re.match(r'^(\\s*)col:\\s*(\\d+)\\s*$', l)\n"
                    + "    if mc:\n"
                    + "        items[cur][2] = i\n"
                    + "        items[cur][4] = int(mc.group(2))\n"
                    + "items = [it for it in items if it[1] is not None and it[2] is not None]\n"
                    + "# 先把 geometry 里的宽高改成当前分辨率，否则 xfdesktop 会认为这份网格是给别的屏幕的\n"
                    + "if gw and gh:\n"
                    + "    for i, l in enumerate(lines):\n"
                    + "        if re.match(r'^\\s*width:\\s*\\d+\\s*$', l):\n"
                    + "            lines[i] = re.sub(r'\\d+\\s*$', str(gw), l)\n"
                    + "        elif re.match(r'^\\s*height:\\s*\\d+\\s*$', l):\n"
                    + "            lines[i] = re.sub(r'\\d+\\s*$', str(gh), l)\n"
                    + "n = len(items)\n"
                    + "print('icons=%d geom=%s' % (n, geom))\n"
                    + "if n > 1:\n"
                    + "    items.sort(key=lambda it: (it[4], it[3]))\n"
                    + "    per = int(math.ceil(n / 2.0)) if n > 8 else n\n"
                    + "    h = gh\n"
                    + "    if h <= 0:\n"
                    + "        for l in lines:\n"
                    + "            mh = re.match(r'^\\s*height:\\s*(\\d+)\\s*$', l)\n"
                    + "            if mh:\n"
                    + "                h = int(mh.group(1))\n"
                    + "                break\n"
                    + "    isz = 72\n"
                    + "    try:\n"
                    + "        x = open('/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml', encoding='utf-8').read()\n"
                    + "        mi = re.search(r'name=\"icon-size\"[^>]*value=\"(\\d+)\"', x)\n"
                    + "        if mi:\n"
                    + "            isz = int(mi.group(1))\n"
                    + "    except Exception:\n"
                    + "        pass\n"
                    + "    if h > 0:\n"
                    + "        max_rows = max(1, int(h * 0.96 / (isz * 2.2)))\n"
                    + "        if per > max_rows:\n"
                    + "            per = max_rows\n"
                    + "    print('h=%d isz=%d per=%d' % (h, isz, per))\n"
                    + "    plan = {}\n"
                    + "    for k, it in enumerate(items):\n"
                    + "        plan[it[1]] = str(k % per)\n"
                    + "        plan[it[2]] = str(k // per)\n"
                    + "    for ln in plan:\n"
                    + "        lines[ln] = re.sub(r':\\s*\\d+\\s*$', ': ' + plan[ln], lines[ln])\n"
                    + "open(p, 'w', encoding='utf-8').write('\\n'.join(lines))\n";

    /**
     * 剪贴板桥（1.17.0）：常驻在桌面会话里，替 App 守着 X 的 CLIPBOARD 选区。
     * App 把文字写进 /root/.clipboard/in.txt 再更新 in.sig，这里读到变化就 pkill 旧的
     * xclip、用新的内容重新持有选区 —— 桌面里 Ctrl+V 拿到的就是刚送来的原文（UTF-8，中文可用）。
     */
    private static final String CLIPD_PY =
            "import os, subprocess, time\n"
                    + "BASE = '/root/.clipboard'\n"
                    + "IN = os.path.join(BASE, 'in.txt')\n"
                    + "SIG = os.path.join(BASE, 'in.sig')\n"
                    + "LOG = '/tmp/clipd.log'\n"
                    + "def log(m):\n"
                    + "    try:\n"
                    + "        open(LOG, 'a').write(time.strftime('%H:%M:%S ') + m + '\\n')\n"
                    + "    except Exception:\n"
                    + "        pass\n"
                    + "def apply_text():\n"
                    + "    try:\n"
                    + "        data = open(IN, 'rb').read()\n"
                    + "    except Exception as e:\n"
                    + "        log('read failed: %s' % e)\n"
                    + "        return\n"
                    + "    if not data:\n"
                    + "        return\n"
                    + "    try:\n"
                    + "        subprocess.call(['pkill', '-x', 'xclip'], stdout=subprocess.DEVNULL,\n"
                    + "                        stderr=subprocess.DEVNULL)\n"
                    + "    except Exception:\n"
                    + "        pass\n"
                    + "    env = dict(os.environ)\n"
                    + "    env.setdefault('DISPLAY', ':1')\n"
                    + "    try:\n"
                    + "        p = subprocess.Popen(['xclip', '-selection', 'clipboard', '-i'],\n"
                    + "                             stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,\n"
                    + "                             stderr=subprocess.DEVNULL, env=env)\n"
                    + "        p.stdin.write(data)\n"
                    + "        p.stdin.close()\n"
                    + "        log('set %d bytes' % len(data))\n"
                    + "    except Exception as e:\n"
                    + "        log('xclip failed: %s' % e)\n"
                    + "def main():\n"
                    + "    try:\n"
                    + "        os.makedirs(BASE)\n"
                    + "    except Exception:\n"
                    + "        pass\n"
                    + "    last = None\n"
                    + "    while True:\n"
                    + "        try:\n"
                    + "            st = os.stat(SIG)\n"
                    + "            cur = (int(st.st_mtime_ns), st.st_size)\n"
                    + "        except OSError:\n"
                    + "            cur = None\n"
                    + "        if cur is not None and cur != last:\n"
                    + "            last = cur\n"
                    + "            apply_text()\n"
                    + "        time.sleep(0.35)\n"
                    + "main()\n";

    /** 桌面启动脚本：重启 VNC 会话，无密码 + 仅监听本机，供 App 内置客户端连接 */
    private static final String START_DESKTOP_SH =
            "#!/bin/sh\n"
                    + "export USER=root\n"
                    + "export HOME=/root\n"
                    // 中文界面：桌面、面板、终端全部跟着 locale 走
                    + "export LANG=zh_CN.UTF-8\n"
                    + "export LANGUAGE=zh_CN:zh\n"
                    + "export LC_ALL=zh_CN.UTF-8\n"
                    // 1.23.0：时区跟着平板走（App 进首页时把 IANA 名写到这个文件里），
                    // 顶栏时钟、date、文件时间戳才不会停在 UTC 八小时前
                    + "TZID=$(head -1 /root/.config/linuxbox/tz 2>/dev/null)\n"
                    + "if [ -n \"$TZID\" ]; then\n"
                    + "  export TZ=\"$TZID\"\n"
                    + "  if [ -f \"/usr/share/zoneinfo/$TZID\" ]; then\n"
                    + "    cp -f \"/usr/share/zoneinfo/$TZID\" /etc/localtime 2>/dev/null || true\n"
                    + "    echo \"$TZID\" > /etc/timezone 2>/dev/null || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "echo \">>> 时区 TZ=${TZ:-未设置} · $(date '+%Y-%m-%d %H:%M:%S %Z')\"\n"
                    // DBus 会话总线的硬前提：/etc/machine-id 必须是 32 位十六进制。
                    // 原版 rootfs 里这个文件是 0 字节，dbus-daemon 会直接报
                    // 「Cannot spawn a message bus without a machine-id」起不来，
                    // 于是 xfconfd / xfsettingsd / gvfs 全都没有，点桌面上的图标就会弹
                    // 「无法运行 …此功能需要有文件管理器服务存在(比如 Thunar 所提供的功能)」。
                    // 所以每次进桌面先把 machine-id 修好，再起会话总线。
                    + "if ! grep -Eq '^[0-9a-f]{32}$' /etc/machine-id 2>/dev/null; then\n"
                    + "  chmod u+w /etc/machine-id 2>/dev/null || true\n"
                    + "  MID=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr -d '-')\n"
                    + "  [ -n \"$MID\" ] || MID=$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \\n')\n"
                    + "  printf '%s\\n' \"$MID\" > /etc/machine-id 2>/dev/null || true\n"
                    + "  echo \">>> 已生成 machine-id：$(cat /etc/machine-id 2>/dev/null)\"\n"
                    + "fi\n"
                    + "mkdir -p /var/lib/dbus /run/dbus 2>/dev/null || true\n"
                    + "if [ ! -e /var/lib/dbus/machine-id ]; then\n"
                    + "  cp -f /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null "
                    + "|| ln -sf /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true\n"
                    + "fi\n"
                    + "if [ -z \"$DBUS_SESSION_BUS_ADDRESS\" ] && command -v dbus-daemon >/dev/null 2>&1; then\n"
                    + "  DBUS_SESSION_BUS_ADDRESS=$(dbus-daemon --session --fork --print-address 2>/dev/null)\n"
                    + "  export DBUS_SESSION_BUS_ADDRESS\n"
                    + "fi\n"
                    // 总线地址落一份文件：后面手工跑的 dock / 商城 / 终端也能连上同一个会话
                    + "if [ -n \"$DBUS_SESSION_BUS_ADDRESS\" ]; then\n"
                    + "  mkdir -p /root/.config/linuxbox\n"
                    + "  echo \"$DBUS_SESSION_BUS_ADDRESS\" > /root/.config/linuxbox/dbus-address\n"
                    + "fi\n"
                    + "echo \"DBUS=$DBUS_SESSION_BUS_ADDRESS\"\n"
                    // 文件管理器自愈：没装 xdg-utils 时，点桌面图标会弹
                    // 「无法运行，此功能需要有文件管理器服务存在」，因为 exo 找不到默认文件管理器
                    + "if [ ! -x /usr/bin/xdg-mime ]; then\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "xdg-utils shared-mime-info desktop-file-utils </dev/null >/dev/null 2>&1 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "    pacman -S --noconfirm --needed xdg-utils shared-mime-info desktop-file-utils "
                    + ">/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if [ -x /usr/bin/xdg-mime ] && [ -f /usr/share/applications/thunar.desktop ]; then\n"
                    + "  xdg-mime default thunar.desktop inode/directory >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "command -v update-desktop-database >/dev/null 2>&1 "
                    + "&& update-desktop-database /usr/share/applications >/dev/null 2>&1 || true\n"
                    // 触控：桌面图标改单击打开，和 Windows 触控习惯一致
                    + "command -v xfconf-query >/dev/null 2>&1 && "
                    + "xfconf-query -c xfce4-desktop -p /desktop-icons/single-click -n -t bool -s true "
                    + ">/dev/null 2>&1 || true\n"
                    + "echo '>>> 文件管理器与触控设置已应用'\n"
                    // 26.04 自愈：apt 装桌面时 postinst 会把 libgdk_pixbuf 软链拉回 2.44（glycin 版），
                    // 一旦被拉回，图标和面板就会崩（黑壁纸 + 只有终端），所以每次进桌面都校正一次
                    + "GP=/usr/lib/aarch64-linux-gnu\n"
                    + "if [ -f $GP/libgdk_pixbuf-2.0.so.0.4200.10 ]; then\n"
                    + "  CUR=$(readlink -f $GP/libgdk_pixbuf-2.0.so.0 2>/dev/null)\n"
                    + "  if [ \"$CUR\" != \"$GP/libgdk_pixbuf-2.0.so.0.4200.10\" ]; then\n"
                    + "    ln -sf libgdk_pixbuf-2.0.so.0.4200.10 $GP/libgdk_pixbuf-2.0.so.0\n"
                    + "    echo '>>> 已把图像栈校正回 gdk-pixbuf 2.42'\n"
                    + "  fi\n"
                    + "  [ -e $GP/libjpeg.so.8 ] || ln -sf libjpeg.so.8.2.2 $GP/libjpeg.so.8\n"
                    + "fi\n"
                    // 外观主题：App 里选的主题写在这里，每次进桌面时落到 GTK / XFCE 配置
                    + "THEME=$(head -1 /root/.config/linuxbox/theme 2>/dev/null)\n"
                    + "[ -n \"$THEME\" ] || THEME=accent\n"
                    // 强调色跟着所选系统走（Ubuntu 橙 / Mint 绿 / CachyOS 青）
                    + "ACCENT_HEX=$(head -1 /root/.config/linuxbox/accent 2>/dev/null)\n"
                    + "[ -n \"$ACCENT_HEX\" ] || ACCENT_HEX='#F88825'\n"
                    // GTK3 里 "Adwaita-dark" 这个主题名无效（不是独立主题目录），
                    // 正确写法是 "Adwaita:dark" 变体 + settings.ini 的 prefer-dark；
                    // 装了 Yaru 就用 Yaru（PC 版 Ubuntu 的默认观感，带橙色强调色）
                    + "if [ ! -d /usr/share/themes/Yaru ]; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "yaru-theme-gtk yaru-theme-icon </dev/null 2>&1 | tail -2 || true\n"
                    + "fi\n"
                    + "YM=0; [ -d /usr/share/themes/Yaru ] && [ -d /usr/share/themes/Yaru-dark ] && YM=1\n"
                    + "if [ \"$THEME\" = \"light\" ]; then\n"
                    + "  GTKDARK=0; ACCENT=0; WMTHEME=Default\n"
                    + "  if [ \"$YM\" = \"1\" ]; then GTHEME=Yaru; WMTHEME=Yaru; else GTHEME=Adwaita; fi\n"
                    + "else\n"
                    + "  GTKDARK=1; WMTHEME=Daloa\n"
                    + "  if [ \"$YM\" = \"1\" ]; then GTHEME=Yaru-dark; WMTHEME=Yaru-dark; else GTHEME='Adwaita:dark'; fi\n"
                    + "  if [ \"$THEME\" = \"dark\" ]; then ACCENT=0; else ACCENT=1; fi\n"
                    + "fi\n"
                    + "ITHEME=Adwaita; [ -d /usr/share/icons/Yaru ] && ITHEME=Yaru\n"
                    // Mint 视觉：源里装了 Mint-Y 就用它（图标 + 主题），否则退回 Adwaita + 绿强调色
                    + "[ -d /usr/share/themes/Mint-Y-Aqua ] && GTHEME=Mint-Y-Aqua\n"
                    + "[ -d /usr/share/icons/Mint-Y ] && ITHEME=Mint-Y\n"
                    // 1.15.0：窗口装饰统一换成自绘 macOS 主题（深色圆角标题栏 + 红黄绿交通灯），三套系统共用
                    + "MAC=/root/.config/linuxbox/mac-theme\n"
                    + "if [ -d \"$MAC\" ] && [ -f \"$MAC/themerc\" ]; then\n"
                    + "  mkdir -p /root/.themes/LinuxBox-mac/xfwm4\n"
                    + "  cp -f \"$MAC\"/*.png /root/.themes/LinuxBox-mac/xfwm4/ 2>/dev/null\n"
                    + "  cp -f \"$MAC/themerc\" /root/.themes/LinuxBox-mac/xfwm4/themerc 2>/dev/null\n"
                    + "  WMTHEME=LinuxBox-mac\n"
                    + "  echo '>>> 已应用 macOS 风格窗口主题（圆角标题栏 + 交通灯）'\n"
                    + "fi\n"
                    + "mkdir -p /root/.config/gtk-3.0 /root/.config/xfce4/xfconf/xfce-perchannel-xml\n"
                    + "printf '[Settings]\\ngtk-theme-name=%s\\ngtk-icon-theme-name=%s\\n"
                    + "gtk-font-name=Noto Sans CJK SC 10\\ngtk-cursor-theme-name=Adwaita\\n"
                    + "gtk-application-prefer-dark-theme=%s\\n' "
                    + "\"$GTHEME\" \"$ITHEME\" \"$GTKDARK\" > /root/.config/gtk-3.0/settings.ini\n"
                    + "if [ \"$ACCENT\" = \"1\" ]; then\n"
                    + "  printf '@define-color theme_selected_bg_color %s;\\n"
                    + "@define-color theme_selected_fg_color #ffffff;\\n"
                    + "@define-color accent_bg_color %s;\\n"
                    + "@define-color accent_color %s;\\n' "
                    + "\"$ACCENT_HEX\" \"$ACCENT_HEX\" \"$ACCENT_HEX\" > /root/.config/gtk-3.0/gtk.css\n"
                    + "else\n"
                    + "  printf '@define-color theme_selected_bg_color %s;\\n"
                    + "@define-color accent_bg_color %s;\\n' "
                    + "\"$ACCENT_HEX\" \"$ACCENT_HEX\" > /root/.config/gtk-3.0/gtk.css\n"
                    + "fi\n"
                    // xfsettingsd 会用自己的 xsettings 覆盖 settings.ini，这里同步改过去
                    + "XS=/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml\n"
                    + "if [ -f \"$XS\" ]; then\n"
                    + "  sed -i \"s|\\\\(name=\\\"ThemeName\\\"[^>]*value=\\\"\\\\)[^\\\"]*|\\\\1$GTHEME|\" \"$XS\"\n"
                    + "  sed -i \"s|\\\\(name=\\\"IconThemeName\\\"[^>]*value=\\\"\\\\)[^\\\"]*|\\\\1$ITHEME|\" \"$XS\"\n"
                    + "  sed -i \"s|\\\\(name=\\\"FontName\\\"[^>]*value=\\\"\\\\)[^\\\"]*|\\\\1Noto Sans CJK SC 10|\" \"$XS\"\n"
                    + "fi\n"
                    // 1.15.0：窗口管理器配置整份重写 —— macOS 主题 + 交通灯放左侧（CMH|）+ 标题居中
                    + "XW=/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\n"
                    + "printf '<?xml version=\"1.0\" encoding=\"UTF-8\"?>\\n"
                    + "<channel name=\"xfwm4\" version=\"1.0\">\\n <property name=\"general\" type=\"empty\">\\n"
                    + "  <property name=\"theme\" type=\"string\" value=\"%s\"/>\\n"
                    + "  <property name=\"button_layout\" type=\"string\" value=\"CMH|\"/>\\n"
                    + "  <property name=\"title_alignment\" type=\"string\" value=\"center\"/>\\n"
                    + "  <property name=\"title_font\" type=\"string\" value=\"Noto Sans CJK SC Bold 11\"/>\\n"
                    + "  <property name=\"use_compositing\" type=\"bool\" value=\"false\"/>\\n"
                    + "  <property name=\"box_move\" type=\"bool\" value=\"true\"/>\\n"
                    + "  <property name=\"box_resize\" type=\"bool\" value=\"true\"/>\\n"
                    + "  <property name=\"double_click_action\" type=\"string\" value=\"maximize\"/>\\n"
                    + "  <property name=\"snap_to_border\" type=\"bool\" value=\"true\"/>\\n"
                    + "  <property name=\"snap_to_window\" type=\"bool\" value=\"true\"/>\\n"
                    + " </property>\\n</channel>\\n' \"$WMTHEME\" > \"$XW\"\n"
                    // 再走一遍 xfconf：xfsettingsd 以 xfconf 为准，sed 只能兜底
                    + "if command -v xfconf-query >/dev/null 2>&1; then\n"
                    + "  (xfconfd >/dev/null 2>&1 &) ; sleep 1\n"
                    + "  xfconf-query -c xsettings -p /Net/ThemeName -n -t string -s \"$GTHEME\" >/dev/null 2>&1 || true\n"
                    + "  xfconf-query -c xsettings -p /Net/IconThemeName -n -t string -s Adwaita >/dev/null 2>&1 || true\n"
                    + "  xfconf-query -c xsettings -p /Net/FontName -n -t string "
                    + "-s 'WenQuanYi Micro Hei 10' >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "echo \"XFCONF=$(xfconf-query -c xsettings -p /Net/ThemeName 2>/dev/null)\"\n"
                    // 壁纸：先按两种常见显示器名（monitorVNC-0 / monitor0）写一份配置，
                    // 再在 xfdesktop 起来后（14 秒）按它实际创建的键位校正一遍，兼容不同 VNC 输出名
                    + "BG=/usr/share/backgrounds/linuxbox.jpg\n"
                    // 1.15.2：每次起桌面都重刷一遍桌面图标（App 升级后图标/快捷键有变化，
                    // 以前只有装系统或 snap 安装时才刷，导致图标样式停在旧版本）
                    + "if [ -x /root/linuxbox-refresh-desktop.sh ]; then "
                    + "bash /root/linuxbox-refresh-desktop.sh >/dev/null 2>&1 || true; fi\n"
                    // 1.15.2：竖屏时换竖版壁纸（$1 是 App 传进来的 GEOM，如 1600x2560）
                    + "BGARG=\"${1:-}\"\n"
                    + "if [ -n \"$BGARG\" ] && [ -f /usr/share/backgrounds/linuxbox-p.jpg ]; then\n"
                    + "  BGW=${BGARG%%x*}\n"
                    + "  BGH=${BGARG##*x}\n"
                    + "  if [ \"$BGW\" -lt \"$BGH\" ] 2>/dev/null; then BG=/usr/share/backgrounds/linuxbox-p.jpg; fi\n"
                    + "fi\n"
                    + "echo \"WALLPAPER=$BG\"\n"
                    + "DS=/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml\n"
                    + "if [ -f \"$BG\" ]; then\n"
                    + "  mkdir -p /root/.config/xfce4/xfconf/xfce-perchannel-xml\n"
                    + "  if [ ! -f \"$DS\" ]; then\n"
                    + "    printf '<?xml version=\"1.0\" encoding=\"UTF-8\"?>\\n"
                    + "<channel name=\"xfce4-desktop\" version=\"1.0\">\\n"
                    + " <property name=\"backdrop\" type=\"empty\">\\n"
                    + "  <property name=\"screen0\" type=\"empty\">\\n"
                    + "   <property name=\"monitorVNC-0\" type=\"empty\">\\n"
                    + "    <property name=\"workspace0\" type=\"empty\">\\n"
                    + "     <property name=\"last-image\" type=\"string\" value=\"%s\"/>\\n"
                    + "     <property name=\"image-style\" type=\"int\" value=\"5\"/>\\n"
                    + "    </property>\\n   </property>\\n"
                    + "   <property name=\"monitor0\" type=\"empty\">\\n"
                    + "    <property name=\"workspace0\" type=\"empty\">\\n"
                    + "     <property name=\"last-image\" type=\"string\" value=\"%s\"/>\\n"
                    + "     <property name=\"image-style\" type=\"int\" value=\"5\"/>\\n"
                    + "    </property>\\n   </property>\\n"
                    + "  </property>\\n </property>\\n</channel>\\n' \"$BG\" \"$BG\" > \"$DS\"\n"
                    + "  fi\n"
                    + "  ( sleep 14\n"
                    + "    for p in $(xfconf-query -c xfce4-desktop -l 2>/dev/null | grep 'last-image$'); do\n"
                    + "      xfconf-query -c xfce4-desktop -p \"$p\" -s \"$BG\" >/dev/null 2>&1 || true\n"
                    + "    done\n"
                    + "    DISPLAY=:1 xfdesktop --reload >/dev/null 2>&1 || true\n"
                    + "  ) >/dev/null 2>&1 &\n"
                    + "fi\n"
                    // 平板触控适配：面板加高到 40px、桌面图标放大到 64px、文件管理器单击打开、
                    // 滚动条加粗到 18px（手指比鼠标指针粗得多，这几项直接决定"能不能点得中"）
                    + "if command -v xfconf-query >/dev/null 2>&1; then\n"
                    // 面板尺寸/位置不在这里改：Dock 的布局由下面整份 xfce4-panel.xml 决定，
                    // 用 xfconf-query 改会被 xfconfd 缓存的值覆盖回去
                    + "  xfconf-query -c thunar -p /misc-single-click -n -t bool -s true "
                    + ">/dev/null 2>&1 || true\n"
                    // 1.26.0：桌面图标再放大一档（48→54 送进 ISZ 换算，128dpi 下约 72px），
                    // 图标之间靠图标网格脚本撑开间距，第一列标签仍然完整
                    + "  xfconf-query -c xfce4-desktop -p /desktop-icons/icon-size -n -t uint -s 54 "
                    + ">/dev/null 2>&1 || xfconf-query -c xfce4-desktop -p /desktop-icons/icon-size -s 54 "
                    + ">/dev/null 2>&1 || true\n"
                    // 图标间距放大一点，手指点图标不会连带点到隔壁
                    + "  xfconf-query -c xfce4-desktop -p /desktop-icons/icon-size -s 54 "
                    + ">/dev/null 2>&1 || true\n"
                    + "  echo '>>> 平板触控参数已应用（面板 44px / 图标 48px / 单击打开）'\n"
                    // xfdesktop 自带的「主文件夹 / 文件系统 / 回收站」是它内部图标，点开一律
                    // 交给 Thunar 的 D-Bus 服务 → 在这里 Thunar 窗口会白屏卡死。所以关掉内置的
                    // 那几个，改用我们自己的 .desktop（见下方 mk_icon）+ 自研文件管理器。
                    + "  for p in show-home show-filesystem show-trash show-removable; do\n"
                    + "    xfconf-query -c xfce4-desktop -p /desktop-icons/file-icons/$p -n -t bool -s false "
                    + ">/dev/null 2>&1 || "
                    + "xfconf-query -c xfce4-desktop -p /desktop-icons/file-icons/$p -s false "
                    + ">/dev/null 2>&1 || true\n"
                    + "  done\n"
                    + "fi\n"
                    + "GTKC=/root/.config/gtk-3.0/gtk.css\n"
                    + "touch \"$GTKC\"\n"
                    // Dock 的圆角 + 悬停高亮（合成器负责半透明，GTK 只负责形状与配色）
                    + "grep -q 'lb-dock' \"$GTKC\" 2>/dev/null || "
                    + "printf '\\n/* lb-dock：macOS 风格 Dock */\\n"
                    + "#XfcePanelWindow { border-radius: 20px; }\\n"
                    + "#XfcePanelWindowContainer { border-radius: 20px; }\\n"
                    + ".xfce4-panel.background .tasklist button { border-radius: 12px; }\\n"
                    + ".xfce4-panel.background .launcher button { border-radius: 12px; }\\n' >> \"$GTKC\"\n"
                    + "grep -q 'linuxbox-touch' \"$GTKC\" 2>/dev/null || "
                    + "printf '\\n/* linuxbox-touch：平板触控适配 */\\n"
                    + "scrollbar slider { min-width: 22px; min-height: 22px; border-radius: 11px; }\\n"
                    + "scrollbar { -GtkScrollbar-has-backward-stepper: false; "
                    + "-GtkScrollbar-has-forward-stepper: false; }\\n"
                    + "treeview.view { min-height: 34px; }\\n"
                    + "menuitem { min-height: 30px; }\\n"
                    + "notebook tab { padding: 6px 14px; }\\n"
                    + "button { min-height: 26px; }\\n' >> \"$GTKC\"\n"
                    // proot 里没有 dbus 会话，xfconfd 起不来，xfsettingsd 也就拿不到主题设置；
                    // GTK_THEME 是 GTK3 的强制覆盖入口，不依赖 xfconf，最可靠
                    + "export GTK_THEME=\"$GTHEME\"\n"
                    + "export GTK2_RC_FILES=/root/.gtkrc-2.0\n"
                    + "echo \"LOCALE=$(locale 2>/dev/null | grep -E '^(LANG|LC_ALL)=' | tr '\\n' ' ') "
                    + "ZH_CN=$(locale -a 2>/dev/null | grep -c zh_CN)\"\n"
                    + "echo \"ZH-MO=$(ls /usr/share/locale/zh_CN/LC_MESSAGES/ 2>/dev/null | wc -l)\"\n"
                    + "echo \"THEME=$THEME($GTHEME)\"\n"
                    // 分辨率由 App 按设备长宽比算好传入，DPI 决定界面缩放（平板适配的关键）
                    + "GEOM=\"${1:-1600x1000}\"\n"
                    + "DPI=\"${2:-120}\"\n"
                    + "echo \"GEOM=$GEOM DPI=$DPI\"\n"
                    // 光标放大：手指比鼠标粗，默认 24px 的光标几乎看不见；按 DPI 等比放大到 30~40px
                    + "XCS=$((DPI * 30 / 120))\n"
                    + "export XCURSOR_SIZE=\"$XCS\"\n"
                    + "export XCURSOR_THEME=Adwaita\n"
                    + "mkdir -p /root/.icons/default\n"
                    + "printf '[Icon Theme]\\nInherits=Adwaita\\n' > /root/.icons/default/index.theme\n"
                    + "echo \"CURSOR=$XCS\"\n"
                    // 1.15.0：桌面图标跟着 DPI 放大（原生 2560 屏 48×1.33≈64，手指才点得中）
                    // 1.26.0：底数抬到 54（≈72px），标签仍按图标宽度居中，不会被裁
                    + "ISZ=$((54 * DPI / 96))\n"
                    + "[ \"$ISZ\" -lt 46 ] && ISZ=46\n"
                    + "if command -v xfconf-query >/dev/null 2>&1; then\n"
                    + "  xfconf-query -c xfce4-desktop -p /desktop-icons/icon-size -s \"$ISZ\" "
                    + ">/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "echo \"ICON_SIZE=$ISZ\"\n"
                    // Xft.dpi 决定 GTK/Qt 的字号与控件大小；写进 xsettings 让所有应用统一
                    + "XDPI=$((DPI * 1024))\n"
                    // 1.15.0：DPI 以前只在 xsettings.xml 里 sed，属性不存在时就静默失败，
                    // 结果所有应用都按 96dpi 渲染（字小且被 App 放大 → 糊）。这里三种方式全写：
                    // xfconf-query 新建属性 + 直接改 xml + Xresources（xstartup 里再 merge 一次）
                    + "if [ -f \"$XS\" ]; then\n"
                    + "  if grep -q 'name=\"DPI\"' \"$XS\"; then\n"
                    + "    sed -i \"s|\\\\(name=\\\"DPI\\\"[^>]*value=\\\"\\\\)[^\\\"]*|\\\\1$XDPI|\" \"$XS\"\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if command -v xfconf-query >/dev/null 2>&1; then\n"
                    + "  xfconf-query -c xsettings -p /Xft/DPI -n -t int -s \"$XDPI\" >/dev/null 2>&1 || "
                    + "xfconf-query -c xsettings -p /Xft/DPI -s \"$XDPI\" >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "mkdir -p /root/.config/linuxbox\n"
                    + "echo \"$DPI\" > /root/.config/linuxbox/dpi\n"
                    + "echo \"$GEOM\" > /root/.config/linuxbox/geom\n"
                    + "SYSN=$(grep -m1 '^NAME=' /etc/os-release 2>/dev/null | cut -d= -f2 | tr -d '\\\"')\n"
                    + "[ -n \"$SYSN\" ] || SYSN=Linux\n"
                    + "echo \"$SYSN\" > /root/.config/linuxbox/system\n"
                    + "printf 'Xft.dpi: %s\\nXft.antialias: 1\\nXft.hinting: 1\\nXft.rgba: rgb\\n"
                    + "Xcursor.size: %s\\nXcursor.theme: Adwaita\\n"
                    // 终端配色跟 macOS 深色终端对齐（默认白底在深色桌面里很扎眼）
                    + "xterm*background: #16181d\\nxterm*foreground: #e8eaef\\n"
                    + "xterm*cursorColor: #f88825\\nxterm*faceName: DejaVu Sans Mono\\n"
                    + "xterm*faceSize: 14\\nxterm*internalBorder: 8\\n"
                    + "xterm*loginShell: true\\nxterm*saveLines: 4000\\n' "
                    + "\"$DPI\" \"$XCS\" > /root/.Xresources\n"
                    + "if command -v xrdb >/dev/null 2>&1; then DISPLAY=:1 xrdb -merge /root/.Xresources "
                    + "2>/dev/null || true; fi\n"
                    // 窗口合成器在 proot 软渲染下只会拖慢帧率，直接关掉
                    + "if [ -f \"$XW\" ]; then\n"
                    + "  if grep -q 'name=\"use_compositing\"' \"$XW\"; then\n"
                    + "    sed -i 's|\\(name=\"use_compositing\"[^>]*value=\"\\)[^\"]*|\\1false|' \"$XW\"\n"
                    + "  fi\n"
                    + "fi\n"
                    + "mkdir -p /tmp/.X11-unix\n"
                    + "chmod 1777 /tmp/.X11-unix\n"
                    + "if [ ! -x /usr/bin/vncserver ] && [ ! -x /usr/bin/Xvnc ]; then\n"
                    + "  echo '>>> VNC 服务文件缺失，正在补装…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --reinstall "
                    + "--no-install-recommends tigervnc-standalone-server tigervnc-common "
                    + "</dev/null 2>&1 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "  pacman -S --noconfirm --needed tigervnc </dev/null 2>&1 | tail -2 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if [ ! -x /usr/bin/xterm ]; then\n"
                    + "  echo '>>> 补装 xterm（面板终端图标依赖它）…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "xterm </dev/null 2>&1 | tail -2 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "  pacman -S --noconfirm --needed xterm </dev/null 2>&1 | tail -2 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    // Dock 半透明要合成器，缺就补装（几十 KB）
                    + "if [ ! -x /usr/bin/xcompmgr ]; then\n"
                    + "  echo '>>> 补装合成器 xcompmgr（Dock 半透明用）…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "xcompmgr </dev/null 2>&1 | tail -2 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "  pacman -S --noconfirm --needed xcompmgr </dev/null 2>&1 | tail -2 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    // 1.15.1：xfdesktop 真机上是「Bail out! Wnck: default_icon_at_size: assertion failed」直接退出，
                    // 表现为桌面全灰、没壁纸没图标。根因是 gdk-pixbuf 没有 SVG loader（图标主题里全是 .svg），
                    // 补 librsvg2-common 再刷一次 loader 缓存即可
                    + "if ! ls /usr/lib/*/gdk-pixbuf-2.0/*/loaders/*svg* >/dev/null 2>&1; then\n"
                    + "  echo '>>> 补装 SVG 图标加载器（桌面图标/壁纸依赖）…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "librsvg2-common adwaita-icon-theme shared-mime-info </dev/null 2>&1 | tail -2 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "    pacman -S --noconfirm --needed librsvg adwaita-icon-theme shared-mime-info "
                    + ">/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "  if command -v gdk-pixbuf-query-loaders >/dev/null 2>&1; then\n"
                    + "    gdk-pixbuf-query-loaders --update-cache >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    // 1.15.1：macOS 顶栏要靠 xprop 读窗口列表（应用名 / 窗口标题 / 关闭最小化），
                    // 精简版 rootfs 里没有 x11-utils，缺了顶栏就只剩「桌面 + 时钟」，补装几十 KB
                    + "if ! command -v xprop >/dev/null 2>&1; then\n"
                    + "  echo '>>> 补装 xprop（macOS 顶栏读窗口用）…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "x11-utils x11-xserver-utils </dev/null 2>&1 | tail -2 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "  pacman -S --noconfirm --needed xorg-xprop xorg-xrdb </dev/null 2>&1 | tail -2 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    // 1.15.4：Falkon 的 deb 在 postinst 里会执行
                    // `ln -s ../hunspell-bdic /usr/share/qt5/qtwebengine_dictionaries`，
                    // 而 26.04 只有 Qt6、没有 /usr/share/qt5 这个父目录 → 报 “ln: No such file or directory”，
                    // 包停在 iF（半配置）状态，dpkg 每次都要抱怨。先把目录补出来就干净了。
                    + "[ -d /usr/share/qt5 ] || mkdir -p /usr/share/qt5 2>/dev/null || true\n"
                    // 1.15.3：wmctrl 用来把新开的浏览器窗口铺满平板（100 KB 级，纯 X11 客户端）
                    + "if ! command -v wmctrl >/dev/null 2>&1; then\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "wmctrl </dev/null >/dev/null 2>&1 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "  pacman -S --noconfirm --needed wmctrl </dev/null >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    // xfce4-terminal 依赖 dbus，在 proot 里点开会静默失败，所以把面板上的终端启动器改指 xterm
                    + "for f in /root/.config/xfce4/panel/launcher-*/*.desktop; do\n"
                    + "  [ -f \"$f\" ] || continue\n"
                    + "  if grep -qi 'terminal' \"$f\" 2>/dev/null; then\n"
                    + "    sed -i 's|^Exec=.*|Exec=/usr/bin/xterm|' \"$f\" 2>/dev/null || true\n"
                    + "  fi\n"
                    + "done\n"
                    + "echo \"TERM: xterm=$(command -v xterm || echo none) xfce4-terminal=$(command -v xfce4-terminal || echo none)\"\n"
                    // 软件中心：Ubuntu 自带的 App Center 是 snap 应用，proot 里跑不了，
                    // 用 Synaptic（纯 apt + GTK，无 snap / 无 polkit）顶上，菜单和桌面都给一个中文入口
                    + "if ! command -v synaptic >/dev/null 2>&1; then\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "  echo '>>> 补装软件中心（Synaptic）…'\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "synaptic </dev/null 2>&1 | tail -2 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if [ ! -f /usr/share/applications/software-center.desktop ]; then\n"
                    + "  printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\n"
                    + "Name=软件中心\\nComment=安装和卸载软件（apt 图形化包管理器）\\n"
                    + "Exec=synaptic\\nIcon=synaptic\\nTerminal=false\\n"
                    + "Categories=System;PackageManager;\\n' "
                    + "> /usr/share/applications/software-center.desktop\n"
                    + "  mkdir -p /root/Desktop\n"
                    + "  cp -f /usr/share/applications/software-center.desktop \"/root/Desktop/软件中心.desktop\" "
                    + "2>/dev/null || true\n"
                    + "  chmod +x \"/root/Desktop/软件中心.desktop\" 2>/dev/null || true\n"
                    + "  gio set \"/root/Desktop/软件中心.desktop\" metadata::trusted true 2>/dev/null || true\n"
                    + "fi\n"
                    // 桌面图标补齐常用应用（存在才建，避免出现点了没反应的死图标）
                    // 1.33.0：图标名先查存在性再写 —— CachyOS 的 base 镜像没装齐图标主题，
                    // 直接写 evince / file-roller 这类名字会变成一张白纸图标（真机截图里一片白页）。
                    // 1.33.1：不只查名字，还要拿到一张够大的图。CachyOS 的 drive-harddisk 只有
                    // AdwaitaLegacy 的 16/22/24px，按名字交给主题渲染出来几乎是一张空白小图。
                    // 这里只收 svg 和 48px 以上的 png，把「名字 → 绝对路径」记下来，
                    // .desktop 里直接写绝对路径，绕开主题按名字查找这条链路。
                    // 1.33.6：这行以前是 while read 逐行回写 —— 在 proot 里每个文件都要走一次 ptrace，
                    // 图标主题里几万个 png/svg 过一遍要三分钟以上，桌面就一直卡在「启动桌面服务」。
                    // 改成 find | grep | awk | sort 一条管道（4 个进程），并且一天内不再重建。
                    + "if [ ! -s /tmp/.lbicon-map ] || [ -n \"$(find /tmp/.lbicon-map -mtime +1 2>/dev/null)\" ]; then\n"
                    + "  find /usr/share/icons /usr/share/pixmaps -type f \\( -name '*.svg' -o -name '*.png' \\) "
                    + "2>/dev/null | grep -E 'scalable|/(48|64|96|128|256)x' "
                    + "| awk '{ n=$0; sub(/^.*\\//,\"\",n); sub(/\\..*$/,\"\",n); print n \"\\t\" $0 }' "
                    + "| sort -u > /tmp/.lbicon-map.tmp\n"
                    + "  mv -f /tmp/.lbicon-map.tmp /tmp/.lbicon-map\n"
                    + "fi\n"
                    + "icon_ok() { cut -f1 /tmp/.lbicon-map 2>/dev/null | grep -qx \"$1\"; }\n"
                    + "icon_path() { _l=$(awk -F'\\t' -v n=\"$1\" '$1==n {print $2}' /tmp/.lbicon-map 2>/dev/null)\n"
                    + "  _s=$(printf '%s\\n' \"$_l\" | grep -m1 '\\.svg$')\n"
                    + "  [ -n \"$_s\" ] || _s=$(printf '%s\\n' \"$_l\" | head -1)\n"
                    + "  printf '%s' \"$_s\"\n"
                    + "}\n"
                    + "mk_icon() {\n"
                    + "  [ -x \"$3\" ] || return 0\n"
                    + "  _ic=\"\"\n"
                    // 1.33.0：第四个参数可指定 App 自带的图标（icons/dock-*.png），有就直接用这张图。
                    // 三套系统的图标主题差别很大（Ubuntu 有 Yaru、Mint 只有 Adwaita/Humanity、
                    // CachyOS 只有 AdwaitaLegacy/Tango），同一个名字在三套系统里会长成三种样子；
                    // 桌面核心入口统一用自带这套（与 Dock 同一张图），切系统不换脸。
                    + "  if [ -n \"$4\" ] && [ -f \"/root/.config/linuxbox/icons/$4\" ]; then\n"
                    + "    _ic=\"/root/.config/linuxbox/icons/$4\"\n"
                    + "  fi\n"
                    + "  if [ -z \"$_ic\" ]; then\n"
                    + "  for _c in $2; do icon_ok \"$_c\" && { _ic=\"$_c\"; break; }; done\n"
                    + "  fi\n"
                    + "  [ -n \"$_ic\" ] || _ic=application-x-executable\n"
                    + "  _p=$(icon_path \"$_ic\")\n"
                    + "  [ -n \"$_p\" ] && _ic=\"$_p\"\n"
                    + "  printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\nName=%s\\n"
                    + "Exec=%s\\nIcon=%s\\nTerminal=false\\nCategories=Utility;\\nX-LinuxBox=1\\n' "
                    + "\"$1\" \"$3\" \"$_ic\" > \"/root/Desktop/$1.desktop\"\n"
                    + "  chmod +x \"/root/Desktop/$1.desktop\" 2>/dev/null || true\n"
                    + "  gio set \"/root/Desktop/$1.desktop\" metadata::trusted true 2>/dev/null || true\n"
                    + "}\n"
                    + "mkdir -p /root/Desktop\n"
                    // 1.33.0：桌面只留本 App 这一套入口。CachyOS 的 base 镜像在 /root/Desktop 里留了一堆
                    // 系统 .desktop（远程桌面、归档管理器、截图、文档查看器…），xfdesktop 还会放「新建空文件」
                    // 模板 —— 三套系统的桌面因此完全不长一个样。带 X-LinuxBox=1 标记的才是我们的，其余清掉。
                    + "for _f in /root/Desktop/*.desktop; do\n"
                    + "  [ -f \"$_f\" ] || continue\n"
                    + "  grep -q '^X-LinuxBox=1$' \"$_f\" 2>/dev/null || rm -f \"$_f\"\n"
                    + "done\n"
                    // 1.33.2：「新建空文件」是 base 镜像在 /root/Desktop 里留的一个 0 字节空文件，
                    // 不是我们建的图标，xfdesktop 就把它当普通文件画在桌面上。只清名字精确匹配且
                    // 大小为 0 的，用户自己放的同名文件（有内容）不动。
                    + "for _n in \"新建空文件\" \"New Empty File\"; do\n"
                    + "  if [ -f \"/root/Desktop/$_n\" ] && [ ! -s \"/root/Desktop/$_n\" ]; then\n"
                    + "    rm -f \"/root/Desktop/$_n\"\n"
                    + "  fi\n"
                    + "done\n"
                    // 1.33.0：三套系统的「能不能上网」对齐。Ubuntu 早就有浏览器，Mint 一直是精简装、
                    // CachyOS 靠 base 镜像自带，结果切过去有的能上网有的不能。这里做一次性兜底：
                    // 一个浏览器都没有时，按包管理器装 falkon（apt / pacman 都有包），只试一次并留标记，
                    // 失败也不挡桌面起来（超时 15 分钟，日志有记录）。
                    + "hasb() { for p in /usr/bin/falkon /usr/bin/chromium /usr/bin/chromium-browser "
                    + "/usr/bin/google-chrome-stable /usr/bin/epiphany-browser /usr/bin/firefox "
                    + "/usr/lib/firefox/firefox; do [ -x \"$p\" ] && return 0; done; return 1; }\n"
                    // 1.33.0：以前失败一次就把 browser-tried 写死、不再重试 —— Mint 精简装正是在
                    // 没刷过软件源的情况下试的，apt 直接「找不到 falkon」，于是永久没有浏览器。
                    // 现在：先 apt-get update / pacman -Sy 刷源再装；失败记次数，最多试 3 次。
                    + "_btc=$(cat /root/.config/linuxbox/browser-tried 2>/dev/null || echo 0)\n"
                    + "case \"$_btc\" in ''|*[!0-9]*) _btc=0;; esac\n"
                    + "if ! hasb && [ \"$_btc\" -lt 3 ]; then\n"
                    + "  echo \">>> 还没有浏览器，后台装 falkon（约 200MB，不挡桌面起来）\"\n"
                    + "  mkdir -p /root/.config/linuxbox\n"
                    // 1.33.4：这段以前是同步跑的 —— apt-get update 在 proot 里刷源要几十秒到几分钟，
                    // 桌面就一直卡在「启动桌面服务」不出画面，超过 175 秒还会被判「桌面没起来」。
                    // 现在整段丢到后台，桌面先起来；装好之后自己补上桌面图标并刷一次 xfdesktop。
                    + "  (\n"
                    // 1.33.5：Mint 上真机踩到的坑 —— dpkg 记号里 falkon 是「已安装」，可 /usr/bin/falkon
                    // 这个文件在磁盘上根本没有（上一次安装被超时杀掉，解包到一半）。apt 于是回答
                    // 「already the newest version」，永远装不上，桌面也就永远没有浏览器。
                    // 这里改成：dpkg 认为装了但二进制不在，就带 --reinstall 把它盖回来。
                    + "    _ri=\n"
                    + "    if command -v apt-get >/dev/null 2>&1; then\n"
                    + "      DEBIAN_FRONTEND=noninteractive timeout 600 apt-get update </dev/null 2>&1 | tail -2\n"
                    + "      if dpkg -s falkon >/dev/null 2>&1; then _ri=--reinstall; fi\n"
                    + "      DEBIAN_FRONTEND=noninteractive timeout 900 apt-get install -y $_ri "
                    + "--no-install-recommends falkon </dev/null 2>&1 | tail -3\n"
                    + "      DEBIAN_FRONTEND=noninteractive timeout 300 apt-get install -y "
                    + "--no-install-recommends galculator </dev/null 2>&1 | tail -2\n"
                    + "    elif command -v pacman >/dev/null 2>&1; then\n"
                    + "      timeout 900 pacman -Sy --noconfirm falkon galculator </dev/null 2>&1 | tail -3\n"
                    + "    fi\n"
                    + "    if hasb; then\n"
                    + "      echo '>>> 浏览器已就绪'\n"
                    + "      rm -f /root/.config/linuxbox/browser-tried\n"
                    + "      mk_icon 浏览器 web-browser /root/browser.sh dock-web.png\n"
                    + "      if [ -x /usr/bin/galculator ]; then mk_icon 计算器 galculator /usr/bin/galculator dock-calc.png; fi\n"
                    + "      DISPLAY=:1 xfdesktop --reload >/dev/null 2>&1 || true\n"
                    + "    else\n"
                    + "      echo '>>> 浏览器没装上（下次进桌面再试，也可稍后在软件商城装）'\n"
                    + "      echo $((_btc+1)) > /root/.config/linuxbox/browser-tried\n"
                    + "    fi\n"
                    + "  ) >/tmp/lb-browser.log 2>&1 &\n"
                    + "fi\n"
                    + "mk_icon 终端 \"xterm xterm-color terminal gnome-terminal\" /usr/bin/xterm dock-term.png\n"
                    // 文件管理器：自研 GTK3 版（Thunar 在 proot 里客户端白屏卡死，不能用）
                    // 三个入口强制重建，老版本残留的 Exec=thunar 必须被覆盖掉
                    + "rm -f \"/root/Desktop/文件.desktop\" \"/root/Desktop/主文件夹.desktop\" "
                    + "\"/root/Desktop/文件系统.desktop\" 2>/dev/null || true\n"
                    + "mk_icon 文件 folder /root/files.sh dock-files.png\n"
                    + "mk_icon 主文件夹 \"user-home folder-home go-home home\" /root/files.sh\n"
                    + "mk_icon 文件系统 \"computer drive-multidisk drive-harddisk\" /root/files.sh\n"
                    + "sed -i 's#^Exec=/root/files.sh$#Exec=/root/files.sh /root/#' "
                    + "\"/root/Desktop/主文件夹.desktop\" 2>/dev/null || true\n"
                    + "sed -i 's#^Exec=/root/files.sh$#Exec=/root/files.sh /#' "
                    + "\"/root/Desktop/文件系统.desktop\" 2>/dev/null || true\n"
                    // 1.17.0：平板存储（/sdcard）直达入口 —— 安卓那边的下载、文档就在这个图标里
                    + "rm -f \"/root/Desktop/平板存储.desktop\" 2>/dev/null || true\n"
                    + "mk_icon 平板存储 \"media-flash drive-removable-media\" /root/files.sh\n"
                    + "sed -i 's#^Exec=/root/files.sh$#Exec=/root/files.sh /sdcard#' "
                    + "\"/root/Desktop/平板存储.desktop\" 2>/dev/null || true\n"
                    // 1.18.0：传入（平板 → Linux 的收件箱）。App 侧直接写这个目录，
                    // 桌面给一个图标，点开就是文件管理器看到的实物
                    + "mkdir -p /root/传入 2>/dev/null || true\n"
                    + "rm -f \"/root/Desktop/传入.desktop\" 2>/dev/null || true\n"
                    + "mk_icon 传入 \"folder-download download\" /root/files.sh\n"
                    + "sed -i 's#^Exec=/root/files.sh$#Exec=/root/files.sh /root/传入#' "
                    + "\"/root/Desktop/传入.desktop\" 2>/dev/null || true\n"
                    + "mk_icon 文字处理 libreoffice-writer /usr/bin/libreoffice\n"
                    + "mk_icon 电子表格 libreoffice-calc /usr/bin/libreoffice\n"
                    + "mk_icon 图像编辑 gimp /usr/bin/gimp\n"
                    + "mk_icon 视频播放 vlc /usr/bin/vlc\n"
                    // 1.33.0：浏览器 / 计算器也放进桌面入口表 —— 三套系统装了什么就显示什么，
                    // 不再出现「Ubuntu 桌面有浏览器图标、Mint 没有」这种按系统分裂的情况。
                    + "if hasb; then mk_icon 浏览器 web-browser /root/browser.sh dock-web.png; fi\n"
                    + "if [ -x /usr/bin/galculator ]; then mk_icon 计算器 galculator /usr/bin/galculator dock-calc.png; fi\n"
                    + "mk_icon 软件商城 system-software-install /root/store.sh dock-soft.png\n"
                    + "if [ -x /opt/vscode/bin/code ]; then mk_icon 'VS Code' \"applications-development accessories-text-editor\" /root/vscode.sh dock-code.png; fi\n"
                    // 1.14.0：Blender（apt 系可装；装了才有桌面图标）
                    + "if [ -x /usr/bin/blender ]; then mk_icon 'Blender 3D' blender /root/blender.sh dock-blender.png; fi\n"
                    // 1.35.0：ArtCraft Launcher 桌面快捷方式。容器里用户自己装的（pacman 包），装了才建；
                    // Exec 指向 /usr/local/bin 包装脚本（修过 winit 在 Xvnc 下把缩放猜成 5.2 的问题），
                    // 图标用包自带的 256px png。这里直接写 .desktop，不再 mk_icon + 事后 sed：
                    // gio set 的信任标记要落在最终文件上，改写过文件后 xfdesktop 会当成「未信任的程序启动器」弹确认框。
                    + "if [ -x /usr/local/bin/artcraft-launcher ]; then\n"
                    + "  _aci=/usr/share/icons/hicolor/256x256/apps/ai.storyteller.artcraft-launcher.png\n"
                    + "  [ -f \"$_aci\" ] || _aci=application-x-executable\n"
                    + "  printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\nName=ArtCraft\\n"
                    + "Exec=/usr/local/bin/artcraft-launcher\\nIcon=%s\\nTerminal=false\\n"
                    + "Categories=Utility;\\nX-LinuxBox=1\\n' \"$_aci\" > /root/Desktop/ArtCraft.desktop\n"
                    + "  chmod +x /root/Desktop/ArtCraft.desktop 2>/dev/null || true\n"
                    + "  gio set /root/Desktop/ArtCraft.desktop metadata::trusted true 2>/dev/null || true\n"
                    + "else\n"
                    + "  rm -f /root/Desktop/ArtCraft.desktop\n"
                    + "fi\n"
                    // 1.33.0：桌面图标文字大小三套系统统一。xfdesktop 没设 label-font-name 时跟着
                    // 各发行版 GTK 主题走 —— 真机对比：同样 72px 图标，Mint 上的字比 Ubuntu 小一圈、
                    // 行距还更大。这里往 xfce4-desktop.xml 补一条固定值（xfdesktop 就是读这个属性），
                    // 已有就不动，用户自己改过的不覆盖。
                    + "XFCD=/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml\n"
                    + "if [ -f \"$XFCD\" ] && ! grep -q 'name=\"label-font-name\"' \"$XFCD\" 2>/dev/null; then\n"
                    + "  if grep -q 'name=\"icon-size\"' \"$XFCD\" 2>/dev/null; then\n"
                    + "    sed -i '/name=\"icon-size\"/a\\        <property name=\"label-font-name\" "
                    + "type=\"string\" value=\"WenQuanYi Micro Hei 10\"/>' \"$XFCD\" 2>/dev/null || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "rm -f \"/root/Desktop/软件中心.desktop\" 2>/dev/null || true\n"
                    // 老版本留下的重复/占位图标清掉（与上面命名冲突会用同一个程序出现两个图标）
                    + "rm -f \"/root/Desktop/播放器.desktop\" \"/root/Desktop/办公套件.desktop\" "
                    + "2>/dev/null || true\n"
                    // 中文环境兜底：locale 与中文字体缺失时补装（24.04 走 librsvg，图标解码无沙箱问题）
                    + "if [ ! -f /root/.config/xfce4/.zh-ready2 ]; then\n"
                    + "  echo '>>> 准备中文环境'\n"
                    + "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "locales fonts-wqy-microhei fonts-wqy-zenhei fontconfig "
                    + "language-pack-zh-hans language-pack-zh-hans-base "
                    + "</dev/null 2>&1 | tail -3\n"
                    + "  if [ -f /etc/locale.gen ]; then\n"
                    + "    sed -i 's/^# *zh_CN.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen\n"
                    + "    grep -q '^zh_CN.UTF-8' /etc/locale.gen || "
                    + "echo 'zh_CN.UTF-8 UTF-8' >> /etc/locale.gen\n"
                    + "    locale-gen >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "  printf 'LANG=zh_CN.UTF-8\\nLANGUAGE=zh_CN:zh\\nLC_ALL=zh_CN.UTF-8\\n' "
                    + "> /etc/default/locale\n"
                    + "  mkdir -p /root/.config/gtk-3.0 /root/.config/xfce4 && touch /root/.config/xfce4/.zh-ready2\n"
                    + "fi\n"
                    // 1.33.1：桌面上的「新建空文件」不是我们建的图标，是 xfdesktop 按 XDG 模板目录
                    // 铺出来的模板项。把 XDG_TEMPLATES_DIR 指到一个空目录，这个图标就不再出现。
                    + "mkdir -p /root/.lb-templates /root/.config\n"
                    + "touch /root/.config/user-dirs.dirs\n"
                    + "if grep -q '^XDG_TEMPLATES_DIR=' /root/.config/user-dirs.dirs 2>/dev/null; then\n"
                    + "  sed -i 's#^XDG_TEMPLATES_DIR=.*#XDG_TEMPLATES_DIR=\"$HOME/.lb-templates\"#' "
                    + "/root/.config/user-dirs.dirs\n"
                    + "else\n"
                    + "  echo 'XDG_TEMPLATES_DIR=\"$HOME/.lb-templates\"' >> /root/.config/user-dirs.dirs\n"
                    + "fi\n"
                    + "rm -f /root/Templates/* 2>/dev/null || true\n"
                    // GTK3 直接读 settings.ini，比 xfconf 更可靠（xfconfd 在 proot 里不一定活着）
                    + "if [ ! -f /root/.config/gtk-3.0/settings.ini ]; then\n"
                    + "  mkdir -p /root/.config/gtk-3.0\n"
                    + "  printf '[Settings]\\ngtk-theme-name=Adwaita\\ngtk-icon-theme-name=Adwaita\\n"
                    + "gtk-font-name=WenQuanYi Micro Hei 10\\ngtk-cursor-theme-name=Adwaita\\n' "
                    + "> /root/.config/gtk-3.0/settings.ini\n"
                    + "fi\n"
                    + "echo \"CJK-FONT: $(fc-list :lang=zh 2>/dev/null | head -2 | tr '\\n' ' ')\"\n"
                    + "grep -o 'value=\"[^\"]*\"' "
                    + "/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml 2>/dev/null "
                    + "| head -3 | tr '\\n' ' '\n"
                    + "echo ''\n"
                    // TigerVNC 1.14（Ubuntu 26.04）把配置目录从 ~/.vnc 改成了 ~/.config/tigervnc，
                    // 若只留旧目录会触发 "Could not migrate" 直接退出，所以两处都准备，并优先用新路径
                    // 网络：proot 里的 glibc 走不了 Android 的 netd，只能直连公网 DNS；
                    // 某些包（resolvconf / systemd-resolved）会把 /etc/resolv.conf 改成软链或空文件，
                    // 每次进桌面补回来，并顺手做一次解析自检写进日志
                    + "if ! grep -q '223.5.5.5' /etc/resolv.conf 2>/dev/null; then\n"
                    + "  printf 'nameserver 223.5.5.5\\nnameserver 119.29.29.29\\n"
                    + "nameserver 114.114.114.114\\n' > /etc/resolv.conf\n"
                    + "fi\n"
                    + "echo \"NET: $(getent hosts www.baidu.com 2>/dev/null | head -1)\"\n"
                    // Python 开发：pip 走清华 PyPI 镜像；去掉 Arch 的 EXTERNALLY-MANAGED 标记，pip install 直接可用
                    + "if [ ! -f /etc/pip.conf ] && command -v python3 >/dev/null 2>&1; then\n"
                    + "  printf '[global]\\nindex-url = https://pypi.tuna.tsinghua.edu.cn/simple\\n"
                    + "trusted-host = pypi.tuna.tsinghua.edu.cn\\ntimeout = 60\\n"
                    + "root-user-action = ignore\\n' > /etc/pip.conf 2>/dev/null || true\n"
                    + "fi\n"
                    + "rm -f /usr/lib/python3*/EXTERNALLY-MANAGED 2>/dev/null || true\n"
                    + "XSTART=/root/.config/tigervnc/xstartup\n"
                    + "mkdir -p /root/.config/tigervnc /root/.vnc\n"
                    + "cat > $XSTART <<'XEOF'\n"
                    + XSTARTUP_SH
                    + "XEOF\n"
                    + "cp -f $XSTART /root/.vnc/xstartup 2>/dev/null || true\n"
                    + "chmod +x $XSTART /root/.vnc/xstartup 2>/dev/null || true\n"
                    // ---- macOS 风格底部 Dock ----
                    // 早期版本是靠改 xfce4-panel.xml 把面板伪装成 Dock，实测在 proot 里不可控
                    // （glycin/bwrap 崩、length/position 被 xfconfd 缓存盖掉），已改为自研 GTK3 Dock：
                    // 一条居中的半透明圆角条，左边应用图标、中间窗口列表、右边时钟。
                    // 这里只准备环境，真正启动放到 X 起来之后（见下方 STARTDOCK）。
                    + "mkdir -p /root/.config/linuxbox/icons /usr/share/applications\n"
                    + "echo \"$DPI\" > /root/.config/linuxbox/dpi\n"
                    + "[ -x /root/files.sh ] && printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\n"
                    + "Name=主文件夹\\nComment=文件管理器\\nExec=/root/files.sh /root\\nIcon=user-home\\n"
                    + "Terminal=false\\nCategories=System;FileManager;\\n' "
                    + "> /usr/share/applications/lb-files.desktop\n"
                    + "[ -x /usr/bin/xterm ] && printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\n"
                    + "Name=终端\\nComment=命令行\\nExec=xterm\\nIcon=xterm-color\\nTerminal=false\\n"
                    + "Categories=System;TerminalEmulator;\\n' > /usr/share/applications/lb-term.desktop\n"
                    + "if [ -x /root/browser.sh ]; then printf '[Desktop Entry]\\nVersion=1.0\\n"
                    + "Type=Application\\nName=浏览器\\nComment=上网浏览网页\\nExec=/root/browser.sh %u\\n"
                    + "Icon=web-browser\\nTerminal=false\\nMimeType=x-scheme-handler/http;"
                    + "x-scheme-handler/https;text/html;\\nCategories=Network;WebBrowser;\\n' "
                    + "> /usr/share/applications/lb-web.desktop\n"
                    + "fi\n"
                    + "if [ -x /usr/bin/synaptic ]; then printf '[Desktop Entry]\\nVersion=1.0\\n"
                    + "Type=Application\\nName=软件中心\\nComment=安装与卸载软件\\nExec=synaptic\\n"
                    + "Icon=synaptic\\nTerminal=false\\nCategories=System;PackageManager;\\n' "
                    + "> /usr/share/applications/lb-software.desktop\n"
                    + "fi\n"
                    // 软件商城（1.10.0）：自研 GTK3 商城，pacman / apt 双后端，中文搜索
                    + "if [ -x /root/store.sh ]; then printf '[Desktop Entry]\\nVersion=1.0\\n"
                    + "Type=Application\\nName=软件商城\\nComment=找软件、一键安装卸载\\n"
                    + "Exec=/root/store.sh\\nIcon=system-software-install\\nTerminal=false\\n"
                    + "Categories=System;PackageManager;\\n' > /usr/share/applications/lb-store.desktop\n"
                    + "fi\n"
                    // VS Code（装了才有入口，避免死图标）
                    + "if [ -x /opt/vscode/bin/code ] && [ -x /root/vscode.sh ]; then "
                    + "printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\nName=VS Code\\n"
                    + "Comment=写代码 / Python 开发\\nExec=/root/vscode.sh %%F\\n"
                    + "Icon=accessories-text-editor\\nTerminal=false\\n"
                    + "Categories=Development;TextEditor;\\n' > /usr/share/applications/lb-code.desktop\n"
                    + "fi\n"
                    // 1.14.0：Blender 3D 建模（装了才有菜单项；自带 blender.desktop 的 Exec 也改成走启动器，
                    // 否则从「所有应用程序」里点它没有软件渲染 / XDG_RUNTIME_DIR 环境会直接崩）
                    + "if [ -x /usr/bin/blender ] && [ -x /root/blender.sh ]; then printf '[Desktop Entry]\\n"
                    + "Version=1.0\\nType=Application\\nName=Blender 3D\\nComment=3D 建模 / 雕刻 / 动画 / 渲染\\n"
                    + "Exec=/root/blender.sh %%F\\nIcon=blender\\nTerminal=false\\n"
                    + "Categories=Graphics;3DGraphics;\\n' > /usr/share/applications/lb-blender.desktop\n"
                    + "  [ -f /usr/share/applications/blender.desktop ] && sed -i 's|^Exec=blender.*|Exec=/root/blender.sh %F|' "
                    + "/usr/share/applications/blender.desktop\n"
                    + "fi\n"
                    + "if [ -x /usr/bin/xfce4-settings-manager ]; then printf '[Desktop Entry]\\n"
                    + "Version=1.0\\nType=Application\\nName=设置\\nComment=系统设置\\n"
                    + "Exec=xfce4-settings-manager\\nIcon=preferences-system\\nTerminal=false\\n' "
                    + "> /usr/share/applications/lb-settings.desktop\n"
                    + "fi\n"
                    + "update-desktop-database -q /usr/share/applications 2>/dev/null || true\n"
                    + "rm -rf /root/.config/xfce4/panel /root/.config/linuxbox/.dock-v1 "
                    + "/root/.config/linuxbox/.dock-v2 2>/dev/null || true\n"
                    + "if python3 -c 'import gi' >/dev/null 2>&1; then\n"
                    + "  echo '>>> Dock: 自研 GTK3 Dock（已禁用 xfce4-panel）'\n"
                    + "else\n"
                    + "  echo '>>> Dock: 本系统缺 python3-gi，退回 XFCE 面板'\n"
                    + "fi\n"
                    // 每次进桌面都重写一遍：xfconfd 会把频道缓存在内存里，必须先让它退出，
                    // 1.32.0：进系统就该是干净桌面。镜像里若带 XFCE 会话恢复，
                    // 上次关桌面时开着的终端会被原样复活；本项目从不跑 xfce4-session，
                    // 但缓存里留着东西时也可能被拉起来复原窗口 —— 一律清掉
                    + "rm -rf /root/.cache/sessions/* 2>/dev/null || true\n"
                    + "vncserver -kill :1 >/dev/null 2>&1 || true\n"
                    + "sleep 1\n"
                    + "vncserver :1 -geometry \"$GEOM\" -dpi \"$DPI\" -depth 24 -localhost yes "
                    + "-SecurityTypes None -xstartup $XSTART </dev/null >/tmp/vnc.log 2>&1\n"
                    + "VNC_RC=$?\n"
                    + "echo \"VNC_EXIT=$VNC_RC\"\n"
                    // Arch/CachyOS 里的 vncserver 与 Debian 的参数不兼容（会直接 usage 退出 2），
                    // 这种情况改为直接拉起 Xvnc，再手工执行 xstartup，效果等价
                    + "if [ \"$VNC_RC\" != \"0\" ] || ! pgrep -x Xtigervnc >/dev/null 2>&1; then\n"
                    + "  echo '>>> vncserver 包装脚本不可用（非 Debian 系），改为直接拉起 Xvnc'\n"
                    + "  pkill -x Xtigervnc >/dev/null 2>&1 || true\n"
                    + "  mkdir -p /tmp/.X11-unix; chmod 1777 /tmp/.X11-unix\n"
                    + "  [ -f /root/.Xauthority ] || : > /root/.Xauthority\n"
                    + "  Xvnc :1 -geometry \"$GEOM\" -depth 24 -dpi \"$DPI\" -rfbport "
                    + Config.VNC_PORT + " -localhost=1 -SecurityTypes None "
                    // 1.35.0：VNC 只监听 127.0.0.1 且无认证，黑名单没有安全价值，
                    // 反而会被高频端口探测 / 重连误触发，把本机拉黑后桌面画面永远出不来。
                    + "-BlacklistThreshold=0 -BlacklistTimeout=0 "
                    + "-auth /root/.Xauthority -desktop \"LinuxBox\" "
                    + "</dev/null >/tmp/vnc.log 2>&1 &\n"
                    + "  sleep 4\n"
                    + "  echo \"XVNC_PID=$(pgrep -x Xvnc | head -1)\"\n"
                    + "  DISPLAY=:1 sh \"$XSTART\" </dev/null >/tmp/xstart.log 2>&1 &\n"
                    + "  sleep 3\n"
                    + "fi\n"
                    // 终端与桌面组件统一由 xstartup 拉起，这里只等它落位并汇报
                    // X 起来之后接管任务栏：能跑 GTK3 就用自研 Dock（并停掉 xfce4-panel），
                    // 缺 python3-gi 的发行版保留 XFCE 面板，保证至少有一条可用的任务栏
                    + "export DISPLAY=:1\n"
                    + "export GLYCIN_DISABLE_SANDBOX=i-know-the-risks\n"
                    + "sleep 5\n"
                    + "STARTDOCK=no\n"
                    // 1.14.0：Ubuntu / Mint 的新装桌面如果没带上 python3-gi，自研 Dock 会退回 XFCE 面板；
                    // 每次进桌面自愈一次（缺什么装什么，几 MB，失败不影响桌面）
                    + "if ! python3 -c 'import gi' >/dev/null 2>&1; then\n"
                    + "  echo '>>> 自研 Dock 需要 python3-gi，正在补装…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "python3-gi gir1.2-gtk-3.0 gir1.2-gdkpixbuf-2.0 </dev/null >/dev/null 2>&1 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "    pacman -S --noconfirm --needed python-gobject >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if [ -f /root/.config/linuxbox/dock.py ] && python3 -c 'import gi' >/dev/null 2>&1; then\n"
                    + "  if [ -f /root/startdock.sh ]; then\n"
                    + "    sh /root/startdock.sh\n"
                    + "    STARTDOCK=yes\n"
                    + "  fi\n"
                    + "fi\n"
                    + "if [ \"$STARTDOCK\" = no ]; then\n"
                    + "  echo 'DOCK: 未启用，保留 XFCE 面板'\n"
                    + "  if ! pgrep -x xfce4-panel >/dev/null 2>&1; then\n"
                    + "    xfce4-panel >/tmp/xfce4-panel.log 2>&1 &\n"
                    + "    sleep 2\n"
                    + "  fi\n"
                    + "fi\n"
                    + "echo \"DOCK_PID=$(cat /root/.config/linuxbox/dock.pid 2>/dev/null)\"\n"
                    // 1.15.1：Xft.dpi 的关键一笔。Xvnc 报的物理尺寸是 0mm×0mm，
                    // 会话启动瞬间 xfsettingsd / GTK 会按「屏幕 DPI 算不出来」落到 500dpi，
                    // 结果整套桌面字号被放大 5 倍（顶栏文字竖排、窗口标题只剩上半截）。
                    // 等所有组件都起来后再 merge 一次 .Xresources（Xft.dpi=128），值就稳定住
                    + "DISPLAY=:1 xrdb -merge /root/.Xresources >/dev/null 2>&1 || true\n"
                    + "echo \"XFT_DPI=$(DISPLAY=:1 xrdb -query 2>/dev/null "
                    + "| sed -n 's/^Xft.dpi:[[:space:]]*//p' | head -1)\"\n"
                    // 1.15.1 关键修复：这块屏的 Xvnc 用 RandR 报 0mm×0mm，GTK/GDK 算出来的
                    // gtk-xft-dpi 恒为 512000（500dpi），而且不理会 Xft.dpi 资源 —— 于是图标文字、
                    // 窗口标题全被放大 5 倍（桌面图标只剩一排省略号）。GDK_DPI_SCALE 是 GTK3 唯一
                    // 能压回真实字号的开关：scale = 目标 dpi / GDK 认为的 dpi
                    + "RESD=$(DISPLAY=:1 python3 -c 'import gi;gi.require_version(\"Gdk\",\"3.0\");"
                    + "from gi.repository import Gdk;print(int(Gdk.Screen.get_default().get_resolution()))' "
                    + "2>/dev/null)\n"
                    + "case \"$RESD\" in ''|*[!0-9]*) RESD=0 ;; esac\n"
                    + "[ \"$RESD\" -ge 96 ] 2>/dev/null || RESD=96\n"
                    + "GDKS=$(awk \"BEGIN{printf \\\"%.4f\\\", $DPI/$RESD}\")\n"
                    + "echo \"GDK: res=$RESD dpi=$DPI scale=$GDKS\"\n"
                    + "echo \"$GDKS\" > /root/.config/linuxbox/gdk-scale\n"
                    + "export GDK_DPI_SCALE=\"$GDKS\"\n"
                    + "if command -v xfconf-query >/dev/null 2>&1; then\n"
                    + "  xfconf-query -c xsettings -p /Xft/DPI -s \"$XDPI\" >/dev/null 2>&1 || true\n"
                    + "  xfconf-query -c xfwm4 -p /general/title_font -n -t string "
                    + "-s 'Noto Sans CJK SC Bold 11' >/dev/null 2>&1 || "
                    + "xfconf-query -c xfwm4 -p /general/title_font -s 'Noto Sans CJK SC Bold 11' "
                    + ">/dev/null 2>&1 || true\n"
                    + "fi\n"
                    // 关键：xfdesktop / xfwm4 在 Xft.dpi 还是 500 的那一刻就启动了，字号被算成 5 倍，
                    // 桌面图标的文字宽度只够显示出一串省略号、窗口标题只剩上半截。dpi 落定后必须重起它们，
                    // 让它们按 128dpi 重新排版（否则要等下一次崩溃被看门狗拉起才正常）
                    // 1.15.6：桌面图标网格自愈。icons.screen0.yaml 记的是「第几行第几列」，
                    // 以前探测留下的 sed*/临时文件会和真图标抢同一个格子 —— 叠在上面的那个点不开
                    // （表现就是「终端图标点了没反应」）；分辨率变了旧网格还会把图标排到屏幕外。
                    + "rm -f /root/Desktop/sed* /root/Desktop/tty* /root/Desktop/*.tmp "
                    + ">/dev/null 2>&1 || true\n"
                    + "GDW=\"${GEOM%%x*}\"\n"
                    + "GIY=/root/.config/xfce4/desktop/icons.screen0.yaml\n"
                    + "GRESET=0\n"
                    + "if [ -f \"$GIY\" ] && ! grep -q \"width: $GDW\" \"$GIY\" 2>/dev/null; then\n"
                    + "  GRESET=1\n"
                    // 1.26.0：以前这里直接 rm 掉 icons.screen0.yaml，等于把整份图标位置清空，
                    // 交给 xfdesktop 自己「按格填」——它会先从左列第 0 行一路排到屏幕最下面
                    // （竖屏留下的行数），剩下的才挪到第二列，看着像一根竖条、末位标签被切掉。
                    // 现在不删文件，只让 icongrid 把 geometry 宽度/高度改成当前分辨率并重排列数，
                    // 位置表还在，xdesktop 起来就能直接按新网格摆好。
                    + "  echo '>>> 桌面图标网格与当前分辨率不符，按新分辨率重排'\n"
                    + "fi\n"
                    + "pkill -x xfdesktop >/dev/null 2>&1 || true\n"
                    + "pkill -x xfwm4 >/dev/null 2>&1 || true\n"
                    + "pkill -x xfce4-panel >/dev/null 2>&1 || true\n"
                    + "sleep 1\n"
                    + "xfwm4 >/tmp/xfwm4.log 2>&1 &\n"
                    + "sleep 1\n"
                    // 1.15.6：图标多了会一路排到屏幕最底下（11 个图标正好贴着底边），
                    // 这里按「视觉顺序」重新分列，超过 8 个就均分成两列，上面留白更干净
                    + "if [ -f /root/linuxbox-icongrid.py ]; then\n"
                    + "  python3 /root/linuxbox-icongrid.py \"$GEOM\" >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "xfdesktop >/tmp/xfdesktop.log 2>&1 &\n"
                    + "sleep 1\n"
                    // Dock 与顶栏也要带上 GDK_DPI_SCALE 重启（它们自己的字号是 CSS 像素，不受影响，
                    // 但里面的 GTK 控件内边距跟着 dpi 走，统一环境后观感才对得上）
                    + "if [ -f /root/startdock.sh ]; then sh /root/startdock.sh >/dev/null 2>&1 || true; fi\n"
                    // ---- 1.17.0：两个系统之间的两座桥 ----
                    // ① 平板存储：把应用层公共目录挂进来之后，桌面里给一个直达入口
                    //   （App 侧已把 /storage/emulated/0 绑到 /sdcard；没授权时这里就是个空目录，
                    //    点一下不会崩，只是没东西可看）
                    + "if [ -d /sdcard ]; then ln -sfn /sdcard /root/平板存储 2>/dev/null || true; fi\n"
                    // 绑没绑上只有这里知道（App 侧的 run-as 环境看不到真实结果），落一份便于排查
                    + "{ echo \"SDCARD_BOUND=$(ls /sdcard 2>/dev/null | wc -l)\"; "
                    + "ls /sdcard 2>&1 | head -12; } > /root/.config/linuxbox/sdcard.txt 2>&1\n"
                    // ② 剪贴板：xclip 只有几十 KB，缺了就补一个；然后起常驻的选区委托
                    + "if ! command -v xclip >/dev/null 2>&1; then\n"
                    + "  echo '>>> 补装剪贴板组件（xclip）…'\n"
                    + "  if command -v apt-get >/dev/null 2>&1; then\n"
                    + "    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "
                    + "xclip </dev/null >/dev/null 2>&1 || true\n"
                    + "  elif command -v pacman >/dev/null 2>&1; then\n"
                    + "    pacman -S --noconfirm --needed xclip >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "mkdir -p /root/.clipboard 2>/dev/null || true\n"
                    + "if [ -f /root/linuxbox-clipd.py ] && command -v xclip >/dev/null 2>&1; then\n"
                    + "  pkill -f linuxbox-clipd.py >/dev/null 2>&1 || true\n"
                    + "  rm -f /root/.clipboard/in.sig 2>/dev/null || true\n"
                    + "  DISPLAY=:1 setsid python3 /root/linuxbox-clipd.py </dev/null "
                    + ">/tmp/clipd.log 2>&1 &\n"
                    + "  echo \"CLIPD=start($(command -v xclip))\"\n"
                    + "else\n"
                    + "  echo 'CLIPD=skip(no xclip)'\n"
                    + "fi\n"
                    // ③ 1.20.0 声音：容器里没有声卡（/proc/asound 不存在），
                    // 所以让 pulseaudio 以 system 模式跑起来，把声音写进一个管道文件（module-pipe-sink），
                    // App 侧读这条管道喂给 Android 的 AudioTrack —— 平板的扬声器就是 Linux 的扬声器。
                    + "if ! command -v pulseaudio >/dev/null 2>&1; then\n"
                    + "  if [ ! -f /root/.config/linuxbox/pa-installed ]; then\n"
                    + "    echo '>>> 首次补装声音组件（pulseaudio）…'\n"
                    + "    if command -v apt-get >/dev/null 2>&1; then\n"
                    + "      DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends pulseaudio pulseaudio-utils </dev/null >/dev/null 2>&1 || true\n"
                    + "    elif command -v pacman >/dev/null 2>&1; then\n"
                    + "      pacman -S --noconfirm --needed pulseaudio </dev/null >/dev/null 2>&1 || true\n"
                    + "    fi\n"
                    + "    touch /root/.config/linuxbox/pa-installed 2>/dev/null || true\n"
                    + "  fi\n"
                    + "fi\n"
                    + "rm -f /root/.config/linuxbox/audio.ok 2>/dev/null || true\n"
                    + "if command -v pulseaudio >/dev/null 2>&1; then\n"
                    + "  export PULSE_SERVER=unix:/run/pulse/native\n"
                    + "  if [ ! -S /run/pulse/native ]; then\n"
                    + "    setsid pulseaudio --system -n --daemonize=no --disallow-exit --exit-idle-time=-1 --log-target=file:/root/.config/linuxbox/pulse.log -L 'module-native-protocol-unix auth-anonymous=1' -L 'module-null-sink sink_name=tablet rate=48000 format=s16le channels=2' -L 'module-always-sink' </dev/null >/dev/null 2>&1 &\n"
                    + "    for i in 1 2 3 4 5 6 7 8 9 10; do\n"
                    + "      [ -S /run/pulse/native ] && break\n"
                    + "      sleep 0.4\n"
                    + "    done\n"
                    + "  fi\n"
                    + "  if [ -S /run/pulse/native ]; then\n"
                    + "    pactl unload-module module-pipe-sink >/dev/null 2>&1 || true\n"
                    + "    pactl list short sinks | grep -q tablet || pactl load-module module-null-sink sink_name=tablet rate=48000 format=s16le channels=2 >/dev/null 2>&1 || true\n"
                    + "    pactl set-default-sink tablet >/dev/null 2>&1 || true\n"
                    + "    touch /root/.config/linuxbox/audio.ok 2>/dev/null || true\n"
                    + "    if command -v parec >/dev/null 2>&1 && [ -f /root/.config/linuxbox/audiod.py ]; then\n"
                    + "      ( python3 /root/.config/linuxbox/audiod.py 47130 >/root/.config/linuxbox/audiod.log 2>&1 & )\n"
                    + "      echo 'AUDIO=start(nullsink+tcp)'\n"
                    + "    else\n"
                    + "      echo 'AUDIO=ready(no bridge)'\n"
                    + "    fi\n"
                    + "  else\n"
                    + "    echo 'AUDIO=fail(no socket)'\n"
                    + "    tail -n 5 /root/.config/linuxbox/pulse.log 2>/dev/null\n"
                    + "  fi\n"
                    + "else\n"
                    + "  echo 'AUDIO=skip(no pulseaudio)'\n"
                    + "fi\n"
                    // 1.32.0：启动收尾把「开机自带的终端窗口」收掉 —— 用户要的是进系统就直接是桌面。
                    // 可能来源：镜像自带的会话恢复、旧版 xstartup 的 xterm 兜底、面板插件残留。
                    // 只在启动收尾做一次，且只关此刻已经在屏上的窗口；之后用户自己点开的终端不受影响。
                    // 想保留就 export LB_KEEP_BOOT_TERM=1 再启动。
                    + "if [ -z \"$LB_KEEP_BOOT_TERM\" ] && command -v wmctrl >/dev/null 2>&1; then\n"
                    // 认窗口类（WM_CLASS）而不是标题：xterm 跑命令后标题会变成命令名（sleep、bash…），
                    // 按标题匹配会漏，且可能误关标题里带 terminal 的文档窗口。
                    // 顺带带出窗口 pid：proot 里没有窗口管理器接管关闭请求，窗口会被撤掉但
                    // xterm 进程还挂着（占内存，也容易被当成"还开着终端"），一并收掉。
                    + "  DISPLAY=:1 wmctrl -lpx 2>/dev/null "
                    + "| awk 'tolower($4) ~ /xterm|terminal|konsole/ {print $1, $3}' "
                    + "| while read -r _wid _bpid; do\n"
                    + "    DISPLAY=:1 wmctrl -i -c \"$_wid\" 2>/dev/null "
                    + "&& echo \">>> 已关闭开机遗留的终端窗口：$_wid\"\n"
                    + "    sleep 0.4\n"
                    + "    if [ -n \"$_bpid\" ] && kill -0 \"$_bpid\" 2>/dev/null; then\n"
                    + "      kill -TERM \"$_bpid\" 2>/dev/null && echo \">>> 终止残留终端进程：$_bpid\"\n"
                    + "    fi\n"
                    + "  done\n"
                    + "fi\n"
                    + "echo \"XTERM_PID=$(pgrep -f 'usr/bin/xterm' | head -1)\"\n"
                    + "tail -n 5 /tmp/xterm.log 2>/dev/null\n"
                    + "tail -n 8 /tmp/vnc.log 2>/dev/null\n"
                    + "tail -n 12 /root/.config/tigervnc/*:1.log 2>/dev/null\n"
                    + "tail -n 12 /root/.vnc/*:1.log 2>/dev/null\n"
                    // 诊断：确认面板/桌面组件是否真的起来了（proot + 无 dbus 环境容易静默退出）
                    + "echo '--- PROCS ---'\n"
                    + "for p in xfce4-session xfwm4 xfdesktop xfce4-panel xfsettingsd; do\n"
                    + "  if pgrep -x \"$p\" >/dev/null 2>&1; then echo \"$p=RUN\"; else echo \"$p=DEAD\"; fi\n"
                    + "done\n"
                    + "echo '--- XSESSION ERR ---'\n"
                    + "tail -n 20 /root/.xsession-errors 2>/dev/null\n"
                    + "echo '--- PANEL LOG ---'\n"
                    + "tail -n 10 /tmp/xfce4-panel.log 2>/dev/null\n"
                    + "echo '--- DESKTOP LOG ---'\n"
                    + "tail -n 6 /tmp/xfdesktop.log 2>/dev/null\n"
                    + "echo '=== 桌面会话已托管，保持运行 ==='\n"
                    // proot 带 --kill-on-exit：本脚本一旦退出，proot 会把 Xtigervnc/XFCE 一起杀掉
                    // 所以这里必须常驻，让 proot 进程一直活着来托管桌面会话。
                    // 1.15.1：常驻的同时兼做看门狗 —— xfdesktop 崩过一次就是整屏灰（没壁纸没图标），
                    // xfwm4 崩了就没有窗口边框，20 秒内自动补起来，用户不用重进桌面
                    + "while true; do\n"
                    + "  sleep 20\n"
                    // 1.16.0：本会话的 X 没了就退出。以前这里只会无限补 xfdesktop，
                    // 遇到「旧会话的托管进程还活着、App 已经起了新会话」时，它会把
                    // xfdesktop 补到新 X 上，桌上就出现两份壁纸/两套图标，还白占内存
                    + "  if ! pgrep -x Xtigervnc >/dev/null 2>&1 && ! pgrep -x Xvnc >/dev/null 2>&1; then\n"
                    + "    echo '>>> X 已退出，本次会话的托管进程结束'\n"
                    + "    exit 0\n"
                    + "  fi\n"
                    + "  for p in xfwm4 xfdesktop; do\n"
                    + "    if ! pgrep -x \"$p\" >/dev/null 2>&1; then\n"
                    // 1.16.0：启动脚本自己也刚拉起过一份，隔 6 秒再确认一次，别再补出第二份
                    + "      sleep 6\n"
                    + "      if pgrep -x \"$p\" >/dev/null 2>&1; then continue; fi\n"
                    + "      echo \">>> $p 已退出，自动重启\"\n"
                    + "      case $p in\n"
                    + "        xfwm4) xfwm4 >/tmp/xfwm4.log 2>&1 & ;;\n"
                    + "        xfdesktop) xfdesktop >/tmp/xfdesktop.log 2>&1 & ;;\n"
                    + "      esac\n"
                    + "    fi\n"
                    + "  done\n"
                    // 1.16.0：重复的组件在 App 侧清理（DesktopService.killOrphans）——
                    // proot 里 kill 的是映射出来的假 PID，脚本里清不掉，别在这里白写
                    + "  if ! pgrep -f 'linuxbox/menubar[.]py' >/dev/null 2>&1; then\n"
                    // 1.27.0：pid 文件丢了但进程还活着时不再补一份，
                    // 否则会出现两个 Dock 叠在一起（实测：深一层的胶囊 + 两份图标）
                    + "    sh /root/startdock.sh >/dev/null 2>&1 || true\n"
                    + "  fi\n"
                    + "done\n";

    // ---------------------------------------------------------------- 软件中心

    /**
     * 软件中心 / snap 兼容层随 App 升级要能补进"已经装好的旧系统"，
     * 所以这几个文件不放在安装流程里，而是每次进首页时校验写入（纯文件 IO，不启容器）。
     */
    public static void ensureAppLayer(Context ctx) {
        // 1.23.0：三套系统各占一个 rootfs，以前只给"当前系统"铺运行时，
        // 结果切到 Mint / CachyOS 时顶栏、声音桥、浏览器启动器、时区都可能还是旧的那一套（CachyOS 干脆没有 menubar.py）。
        // 现在每次进首页把"所有已装系统"都铺一遍，切过去观感与功能和 Ubuntu 完全一致。
        java.util.List<OsFlavor> list = Config.installedFlavors(ctx);
        if (list.isEmpty()) {
            list = new java.util.ArrayList<OsFlavor>();
            list.add(Config.flavor());
        }
        for (OsFlavor f : list) {
            try {
                ensureAppLayerFor(ctx, f);
            } catch (Exception ignored) {
            }
        }
    }

    /** 给某一个系统铺 App 层运行时（顶栏 / Dock / 商城 / 文件 / 声音 / 浏览器 / Blender / 时区）
     *  1.34.0（P4）：供 DistroAdapter.prepareDesktop 调用，改为 public */
    public static void ensureAppLayerFor(Context ctx, OsFlavor f) {
        File rootfs = Config.rootfsDir(ctx, f);
        if (!rootfs.exists()) {
            return;
        }
        try {
            // snap 兼容层只对 apt 系有意义（pacman 系统原生就用 pacman）
            if (f.isApt()) {
                writeFile(new File(rootfs, "usr/local/bin/snap"), SNAP_SHIM_SH, 0755);
                writeFile(new File(rootfs, "usr/share/linuxbox/snap-map.tsv"), SNAP_MAP_TSV, 0644);
            }
            writeFile(new File(rootfs, "root/linuxbox-refresh-desktop.sh"), REFRESH_ICONS_SH, 0755);
            // 1.15.6：桌面图标网格均衡（进桌面时由 start-desktop.sh 调用）
            writeFile(new File(rootfs, "root/linuxbox-icongrid.py"), ICONGRID_PY, 0755);
            // 1.17.0：剪贴板桥（常驻桌面会话，守着 X 的 CLIPBOARD 选区）
            writeFile(new File(rootfs, "root/linuxbox-clipd.py"), CLIPD_PY, 0755);
            File clipDir = new File(rootfs, "root/.clipboard");
            if (!clipDir.exists()) {
                clipDir.mkdirs();
            }
            // 1.13.0：桌面安装脚本随 App 刷新，老系统也能认 full / lite 参数（装桌面时选精简 / 完整）
            writeFile(new File(rootfs, "root/setup-desktop.sh"),
                    desktopScriptFor(f), 0755);
            writeFile(new File(rootfs, "root/.config/linuxbox/accent"),
                    f.accent + "\n", 0644);
            // 1.23.0：容器跟随平板本地时间（顶栏时钟、文件时间戳、apt/日志时间都跟着走）
            applyTimeZone(ctx, rootfs);
            // 1.15.0：壁纸换成 macOS 风格（2560×1600），已装好的系统进首页就得到新壁纸
            try {
                OsFlavor fl = f;
                File bgDir = new File(rootfs, "usr/share/backgrounds");
                if (!bgDir.exists()) {
                    bgDir.mkdirs();
                }
                copyAssetTo(ctx, fl.wallpaperAsset, new File(bgDir, "linuxbox.jpg"));
                // 1.15.2：竖屏壁纸（1600×2560），桌面转成竖屏时按它铺满
                try {
                    copyAssetTo(ctx, fl.wallpaperAssetPortrait(), new File(bgDir, "linuxbox-p.jpg"));
                } catch (Exception ignored) {
                }
            } catch (Exception ignored) {
            }
            // macOS 风格 Dock：dock.py + 启动脚本 + 六张自绘图标，随包升级自动补进已装好的系统
            ensureDock(ctx, rootfs);
            // 桌面启动脚本也一起刷新，让已装好的老系统拿到新的触控适配、Dock 与自愈逻辑
            // （这是 App 自己生成的脚本，不含用户数据，无条件覆盖）
            if (rootfs.exists()) {
                writeFile(new File(rootfs, "root/start-desktop.sh"), START_DESKTOP_SH, 0755);
                // 1.32.0：会话脚本 .vnc/xstartup 以前只在装机那一刻写，老系统会一直用旧脚本 ——
                // 旧版末尾是 "exec xterm" 兜底，于是每次进系统都先看到一个终端窗口。
                // 现在三套系统每次进桌面都刷成同一份：起完会话就 exec sleep 常驻，绝不开终端。
                try {
                    writeFile(new File(rootfs, "root/.vnc/xstartup"), XSTARTUP_SH, 0755);
                    File tvnc = new File(rootfs, "root/.config/tigervnc/xstartup");
                    if (tvnc.getParentFile() != null && tvnc.getParentFile().exists()) {
                        writeFile(tvnc, XSTARTUP_SH, 0755);
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Dock 运行时（自研 GTK3 Dock，替代 XFCE 面板做 macOS 风格任务栏）。
     * 只拷贝，不启动；真正拉起由 start-desktop.sh 在 X 起来之后做。
     */
    private static void ensureDock(Context ctx, File rootfs) {
        try {
            File dir = new File(rootfs, "root/.config/linuxbox");
            File icons = new File(dir, "icons");
            if (!icons.exists()) {
                icons.mkdirs();
            }
            copyAssetTo(ctx, "runtime/dock.py", new File(dir, "dock.py"));
            // 1.15.0：macOS 风格顶部菜单栏（顶栏）+ 左上角 logo
            copyAssetTo(ctx, "runtime/menubar.py", new File(dir, "menubar.py"));
            // DS-001～DS-007：自研桌面壳层的 Desktop Core + Integration Layer。
            // 只拷贝不启动；startdock.sh 设 PYTHONPATH 后由 dock.py / menubar.py 加载。
            // 每次进首页 ensureAppLayer 都会给三套已装系统刷新一遍，三套发行版行为一致。
            for (String f : Config.DESKTOP_SHELL_ASSETS) {
                copyAssetTo(ctx, "runtime/lds/" + f, new File(dir, "lds/" + f));
            }
            // DS-010/011：全屏应用启动器与窗口概览（按需由 Core.open_ui 启动，不进看门狗）。
            // 单独隔离异常：UI 资产缺失/损坏不能影响既有 dock、图标、startdock.sh 的部署。
            try {
                for (String f : Config.DESKTOP_SHELL_UI_ASSETS) {
                    copyAssetTo(ctx, "runtime/" + f, new File(dir, f));
                }
            } catch (Exception e) {
                android.util.Log.w("LinuxBox", "ensureDock: LDS UI assets skipped", e);
            }
            copyAssetTo(ctx, "runtime/mb-logo.png", new File(icons, "mb-logo.png"));
            // 1.15.0：自绘 xfwm4 窗口主题（深色圆角标题栏 + 红黄绿交通灯）
            File macTheme = new File(dir, "mac-theme");
            if (!macTheme.exists()) {
                macTheme.mkdirs();
            }
            try {
                String[] themeFiles = ctx.getAssets().list("runtime/mac-theme");
                if (themeFiles != null) {
                    for (String tf : themeFiles) {
                        copyAssetTo(ctx, "runtime/mac-theme/" + tf, new File(macTheme, tf));
                    }
                }
            } catch (Exception ignored) {
            }
            copyAssetTo(ctx, "runtime/startdock.sh", new File(rootfs, "root/startdock.sh"));
            copyAssetTo(ctx, "runtime/browser.sh", new File(rootfs, "root/browser.sh"));
            for (String n : new String[]{"dock-app", "dock-files", "dock-term",
                    "dock-soft", "dock-set", "dock-win", "dock-web", "dock-code", "dock-blender",
                    "dock-calc"}) {
                copyAssetTo(ctx, "runtime/" + n + ".png", new File(icons, n + ".png"));
            }
            // 1.14.0：Blender 启动器（软件渲染 / 中文 / 平板缩放）与首选项初始化脚本
            copyAssetTo(ctx, "runtime/blender.sh", new File(rootfs, "root/blender.sh"));
            copyAssetTo(ctx, "runtime/blender-init.sh", new File(rootfs, "root/blender-init.sh"));
            // 1.10.0：软件商城（自研 GTK3）+ VS Code 启动器与平板化设置
            copyAssetTo(ctx, "runtime/store.py", new File(dir, "store.py"));
            // 1.11.0：自研文件管理器（Thunar 客户端在本机 proot 里白屏，替换掉）
            copyAssetTo(ctx, "runtime/files.py", new File(dir, "files.py"));
            copyAssetTo(ctx, "runtime/files.sh", new File(rootfs, "root/files.sh"));
            // 1.20.0：声音过桥服务端（parec → TCP 127.0.0.1:47130 → App 的 AudioTrack）
            copyAssetTo(ctx, "runtime/audiod.py", new File(dir, "audiod.py"));
            copyAssetTo(ctx, "runtime/store-catalog.json", new File(dir, "store-catalog.json"));
            copyAssetTo(ctx, "runtime/store.sh", new File(rootfs, "root/store.sh"));
            copyAssetTo(ctx, "runtime/vscode.sh", new File(rootfs, "root/vscode.sh"));
            copyAssetTo(ctx, "runtime/install-vscode.sh", new File(rootfs, "root/install-vscode.sh"));
            copyAssetTo(ctx, "runtime/vscode-settings.json", new File(dir, "vscode-settings.json"));
            File codeUser = new File(rootfs, "root/.config/Code/User/settings.json");
            if (!codeUser.exists()) {
                copyAssetTo(ctx, "runtime/vscode-settings.json", codeUser);
            }
            File codeArgv = new File(rootfs, "root/.config/Code/argv.json");
            if (!codeArgv.exists()) {
                writeFile(codeArgv, "{ \"locale\": \"zh-cn\" }\n", 0644);
            }
            try {
                Os.chmod(new File(rootfs, "root/.config/linuxbox/dock.py").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/.config/linuxbox/menubar.py").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/.config/linuxbox/store.py").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/.config/linuxbox/files.py").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/.config/linuxbox/audiod.py").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/files.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/startdock.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/browser.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/store.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/vscode.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/install-vscode.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/blender.sh").getAbsolutePath(), 0755);
                Os.chmod(new File(rootfs, "root/blender-init.sh").getAbsolutePath(), 0755);
            } catch (Exception ignored) {
            }
            // 1.14.0：装了 Blender 就给它补上桌面菜单项，并把系统自带的 blender.desktop 改成走启动器
            // （自带 Exec=blender 没有 XDG_RUNTIME_DIR，在平板上会直接崩）
            if (Config.existsInRootfs(rootfs, "usr/bin/blender")) {
                writeFile(new File(rootfs, "usr/share/applications/lb-blender.desktop"),
                        "[Desktop Entry]\nVersion=1.0\nType=Application\nName=Blender 3D\n"
                                + "Comment=3D 建模 / 雕刻 / 动画 / 渲染\nExec=/root/blender.sh %F\n"
                                + "Icon=blender\nTerminal=false\nMimeType=application/x-blender;\n"
                                + "Categories=Graphics;3DGraphics;\n", 0644);
                try {
                    File stock = new File(rootfs, "usr/share/applications/blender.desktop");
                    if (stock.exists()) {
                        String t = slurpText(stock);
                        if (t != null && t.contains("Exec=blender") && !t.contains("/root/blender.sh")) {
                            writeFile(stock, t.replaceAll("(?m)^Exec=blender.*$", "Exec=/root/blender.sh %F"), 0644);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 1.23.0 时区桥：把平板所在时区写进容器。
     *
     * 以前三个 rootfs 都是镜像自带的 Etc/UTC，于是桌面顶栏的时钟比平板慢 8 小时、
     * 日期还差一天（凌晨看还在"昨天"），apt 日志、文件时间戳也全是 UTC。
     * 这里做三件事：
     *   1. /etc/timezone 写入 IANA 名（Debian 系读它）；
     *   2. /etc/localtime 直接从 rootfs 自带的 zoneinfo 拷贝 —— 不建软链，
     *      proot 下 /etc/localtime 读到的是 rootfs 里的真实文件，拷贝最稳；
     *   3. 落一份 /root/.config/linuxbox/tz，start-desktop.sh 进桌面时 export TZ，
     *      这样即使某些镜像的 /etc/localtime 被 postinst 覆盖，桌面时钟也还是本地时间。
     */
    public static void applyTimeZone(Context ctx, File rootfs) {
        try {
            String id = java.util.TimeZone.getDefault().getID();
            if (id == null || id.length() == 0) {
                id = "Asia/Shanghai";
            }
            File zone = new File(rootfs, "usr/share/zoneinfo/" + id);
            if (!zone.exists()) {
                zone = new File(rootfs, "usr/share/zoneinfo/Asia/Shanghai");
                if (zone.exists()) {
                    id = "Asia/Shanghai";
                }
            }
            if (!zone.exists()) {
                return;
            }
            writeFile(new File(rootfs, "etc/timezone"), id + "\n", 0644);
            File localtime = new File(rootfs, "etc/localtime");
            // 镜像里的 /etc/localtime 是指向绝对路径 /usr/share/zoneinfo/Etc/UTC 的软链。
            // 这个绝对路径在 App 进程里解析到的是"Android 自己的 /usr/share/zoneinfo"（根本不存在），
            // 所以 File.exists() / delete() 对它都是假的（悬空链），而直接写会顺着链把目标写坏。
            // 正确做法：按"不跟随链接"的方式判断，再用 deleteIfExists 把链本身摘掉。
            java.nio.file.Path lp = java.nio.file.Paths.get(localtime.getAbsolutePath());
            boolean present;
            try {
                present = java.nio.file.Files.exists(lp,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
            } catch (Exception e) {
                present = localtime.exists();
            }
            boolean gone = !present;
            if (present) {
                try {
                    gone = java.nio.file.Files.deleteIfExists(lp);
                } catch (Exception ignored) {
                }
                if (!gone) {
                    File tmp = new File(localtime.getAbsolutePath() + ".lb-old");
                    if (localtime.renameTo(tmp)) {
                        gone = tmp.delete();
                    }
                }
            }
            if (gone) {
                copyFile(zone, localtime);
            }
            writeFile(new File(rootfs, "root/.config/linuxbox/tz"), id + "\n", 0644);
        } catch (Exception ignored) {
        }
    }

    /** 二进制拷贝（cp 一个文件到指定位置） */
    private static void copyFile(File src, File out) throws IOException {
        File p = out.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        try {
            FileOutputStream fo = new FileOutputStream(out);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                }
            } finally {
                fo.close();
            }
        } finally {
            in.close();
        }
    }

    private static String slurpText(File f) {
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                }
            } finally {
                in.close();
            }
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    /** 静态版本的资源释放（ensureAppLayer 是静态入口，不能走实例方法） */
    private static void copyAssetTo(Context ctx, String asset, File out) throws IOException {
        File p = out.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        InputStream in = ctx.getAssets().open(asset);
        try {
            FileOutputStream fo = new FileOutputStream(out);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                }
            } finally {
                fo.close();
            }
        } finally {
            in.close();
        }
    }

    private static void writeFile(File f, String content, int mode) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
        w.write(content);
        w.close();
        try {
            Os.chmod(f.getAbsolutePath(), mode);
        } catch (Exception ignored) {
        }
    }

    /**
     * 用 apt 安装一组软件（软件中心 / 完整版套件都走这里）。
     * 装完自动刷新桌面图标，让新装的软件立刻出现在桌面上。
     */
    public void installSoftware(final String pkgs, final String label, final Callback callback) {
        acquireWakeLock();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String msg = "";
                int total = 0;
                // 1.35.0（INS-004 / INS-005）：保留原始退出码与脱敏输出尾部用于失败分类
                int code = -1;
                final StringBuilder outputTail = new StringBuilder();
                logSession = RuntimeLog.newSessionId();
                for (String p : pkgs.split("\\s+")) {
                    if (p.length() > 0) {
                        total++;
                    }
                }
                try {
                    if (!Config.isInstalled(app)) {
                        throw new IOException("请先完成 Linux 安装");
                    }
                    ensureAppLayer(app);
                    // 1.34.0（P2 / IN-004、IN-005）：装软件前先做安全修复 —— 只在确认无包管理进程时
                    // 清 pacman 残留锁 / .part，或对 dpkg 半配置条目做 --configure -a
                    SystemIntegrity.RepairResult rr = SystemIntegrity.repairSafe(app, Config.flavor(),
                            new SystemIntegrity.Sink() {
                                @Override
                                public void log(String line) {
                                    callback.log(line);
                                }
                            });
                    for (String a : rr.actions) {
                        callback.log("修复：" + a);
                    }
                    for (String s : rr.skipped) {
                        callback.log("  跳过修复：" + s);
                    }
                    boolean apt = Config.flavor().isApt();
                    callback.log("");
                    String cmd;
                    if (pkgs.contains("@vscode")) {
                        // VS Code 不在发行版源里（Arch Linux ARM / Ubuntu 都没有 code 包），
                        // 走官方 linux-arm64 包联网安装器：下载 → 解压 /opt/vscode → 装扩展
                        callback.log("=== 安装 " + label + "（微软官方 linux-arm64 包，约 340 MB）===");
                        callback.progress(5, "准备安装");
                        cmd = "bash /root/install-vscode.sh\n"
                                + "rc=$?\n"
                                + "echo \"VSCODE_RC=$rc\"\n"
                                + "exit $rc\n";
                    } else {
                        // 1.34.0（P4）：apt / pacman 的命令差异交给发行版适配器
                        com.linuxbox.app.distro.DistroAdapter adapter = DistroAdapters.current(app);
                        callback.log("=== 安装 " + label + "（" + total + " 个包，"
                                + ("apt".equals(adapter.getPackageManager()) ? "阿里云 apt 源" : "Arch Linux ARM pacman 源")
                                + "）===");
                        callback.progress(5, "准备安装");
                        cmd = adapter.buildInstallCommand(pkgs, total);
                    }
                    long cmdStart = System.currentTimeMillis();
                    code = ProotShell.runLogged(app, logSession, "installer", cmd, new ProotShell.LineListener() {
                        @Override
                        public void onLine(String line) {
                            callback.log(line);
                            outputTail.append(line).append('\n');
                            if (outputTail.length() > 16000) {
                                outputTail.delete(0, outputTail.length() - 16000);
                            }
                        }
                    });
                    InstallDiagnostics.command(app, logSession, Config.flavorId(), "install-software",
                            cmd, code, System.currentTimeMillis() - cmdStart,
                            outputTail.substring(Math.max(0, outputTail.length() - 1200)));
                    if (code != 0) {
                        throw new IOException("安装命令退出码 " + code);
                    }
                    ok = true;
                    msg = label + " 安装完成";
                    callback.log("");
                    callback.log("✓ " + msg + "，桌面图标已刷新");
                    callback.progress(100, "完成");
                } catch (Exception e) {
                    msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    // 1.35.0（INS-004）：区分网络 / 锁冲突 / 数据库损坏 / 安装失败，并保留原始退出码
                    int rc = code != -1 ? code : PackageFailure.exitCodeOf(msg);
                    PackageManagerCheck.Result pkg = PackageManagerCheck.check(app, Config.flavor());
                    PackageFailure.Info info = PackageFailure.classify(rc, outputTail.toString(), pkg);
                    callback.log("✗ 安装失败（" + info.kind.label + "，原始退出码 " + rc + "）：" + msg);
                    for (String a : info.advice) {
                        callback.log("  建议：" + a);
                    }
                    InstallDiagnostics.failure(app, logSession, Config.flavorId(), "install-software",
                            rc, 0, info.kind.label + "：" + info.reason);
                    for (String a : info.advice) {
                        InstallDiagnostics.recovery(app, logSession, Config.flavorId(),
                                "install-software", false, "建议：" + a);
                    }
                } finally {
                    callback.done(ok, msg);
                    releaseWakeLock();
                }
            }
        }, "linuxbox-software").start();
    }

    /**
     * snap 兼容层。
     * 26.04 的 snapd 能装上、守护进程也能起，但第一次 system check 就死在
     * `cannot mount squashfs image ... failed to setup loop device`（proot 无 CAP_SYS_ADMIN），
     * 外加 AppArmor 不可用，所以真 snap 包在这台平板上来不了。
     * 这里给一个同名命令，把常用 snap 名映射成 apt 包，用法与 snap 一致。
     */
    private static final String SNAP_SHIM_SH =
            "#!/bin/bash\n"
                    + "# snap 兼容层 · 掌上Ubuntu\n"
                    + "# 真 snap 需要挂载 squashfs + AppArmor，proot 内做不到；这里用 apt 等价包替代。\n"
                    + "MAP=/usr/share/linuxbox/snap-map.tsv\n"
                    + "REF=/root/linuxbox-refresh-desktop.sh\n"
                    + "lookup() { awk -F'\\t' -v n=\"$1\" '$1==n {print $2; exit}' \"$MAP\" 2>/dev/null; }\n"
                    + "hint() {\n"
                    + "  echo \"  （proot 无 CAP_SYS_ADMIN，snapd 挂载 squashfs 会失败，故用 apt 包替代）\"\n"
                    + "}\n"
                    + "case \"$1\" in\n"
                    + "  install|add|i)\n"
                    + "    shift\n"
                    + "    if [ $# -eq 0 ]; then echo \"用法: snap install <软件名>  （snap list 看支持哪些）\" >&2; exit 1; fi\n"
                    + "    rc=0\n"
                    + "    for n in \"$@\"; do\n"
                    + "      p=$(lookup \"$n\")\n"
                    + "      if [ -z \"$p\" ]; then\n"
                    + "        echo \"✗ 没有 $n 的 apt 替代包\" >&2\n"
                    + "        hint\n"
                    + "        echo \"  可以试: apt search $n   或在 App 的软件中心里安装\" >&2\n"
                    + "        rc=1\n"
                    + "        continue\n"
                    + "      fi\n"
                    + "      echo \">>> $n → apt 包: $p\"\n"
                    + "      DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $p || rc=$?\n"
                    + "    done\n"
                    + "    [ -x \"$REF\" ] && bash \"$REF\" >/dev/null 2>&1\n"
                    + "    exit $rc\n"
                    + "    ;;\n"
                    + "  remove|rm|uninstall)\n"
                    + "    shift\n"
                    + "    rc=0\n"
                    + "    for n in \"$@\"; do\n"
                    + "      p=$(lookup \"$n\")\n"
                    + "      if [ -n \"$p\" ]; then apt-get remove -y $p || rc=$?; else echo \"未知: $n\" >&2; rc=1; fi\n"
                    + "    done\n"
                    + "    exit $rc\n"
                    + "    ;;\n"
                    + "  list)\n"
                    + "    printf '%-22s %s\\n' \"SNAP 名\" \"替代的 apt 包\"\n"
                    + "    awk -F'\\t' 'NF>=2 {printf \"%-22s %s\\n\", $1, $2}' \"$MAP\"\n"
                    + "    ;;\n"
                    + "  find|search)\n"
                    + "    q=\"${2:-}\"\n"
                    + "    awk -F'\\t' -v q=\"$q\" 'NF>=2 && (index($1,q)>0 || index($2,q)>0) {printf \"%-22s %s\\n\", $1, $2}' \"$MAP\"\n"
                    + "    ;;\n"
                    + "  info)\n"
                    + "    n=\"$2\"\n"
                    + "    p=$(lookup \"$n\")\n"
                    + "    if [ -z \"$p\" ]; then echo \"未知: $n\" >&2; exit 1; fi\n"
                    + "    echo \"snap 名: $n\"\n"
                    + "    echo \"apt 包 : $p\"\n"
                    + "    apt-cache show $p 2>/dev/null | head -8\n"
                    + "    ;;\n"
                    + "  version|--version)\n"
                    + "    echo \"snap     兼容层 1.0（掌上Ubuntu 1.6.0）\"\n"
                    + "    echo \"snapd    unavailable — proot 环境没有 CAP_SYS_ADMIN / AppArmor，\"\n"
                    + "    echo \"         snapd 无法挂载 squashfs（实测: failed to setup loop device），真 snap 不可用。\"\n"
                    + "    ;;\n"
                    + "  refresh|daemon|start|stop|restart|enable|disable|services|changes)\n"
                    + "    echo \"该子命令依赖 snapd 守护进程，proot 里不可用。\" >&2\n"
                    + "    exit 1\n"
                    + "    ;;\n"
                    + "  \"\"|help|-h|--help)\n"
                    + "    echo \"snap 兼容层（掌上Ubuntu）\"\n"
                    + "    echo \"  snap install <软件>   用 apt 装对应 deb 包\"\n"
                    + "    echo \"  snap remove <软件>    卸载\"\n"
                    + "    echo \"  snap list             看支持哪些软件\"\n"
                    + "    echo \"  snap find <关键词>\"\n"
                    + "    echo \"  snap version\"\n"
                    + "    echo \"说明：真 snap 需挂载 squashfs + AppArmor，proot 内不可用，这里用 apt 等价包替代。\"\n"
                    + "    ;;\n"
                    + "  *) echo \"snap: 未知子命令 $1（snap help 看用法）\" >&2; exit 1 ;;\n"
                    + "esac\n";

    /** snap 名 → apt 包映射（只写实测存在的 deb 包） */
    private static final String SNAP_MAP_TSV =
            "firefox\tepiphany-browser\tFirefox 在 26.04 只有 snap 版，改用 deb 版浏览器\n"
                    + "chromium\tepiphany-browser\tChromium 在 26.04 只有 snap 版\n"
                    + "chromium-browser\tepiphany-browser\tChromium 在 26.04 只有 snap 版\n"
                    + "libreoffice\tlibreoffice-writer libreoffice-calc libreoffice-impress\t办公套件\n"
                    + "gimp\tgimp\t图像编辑\n"
                    + "inkscape\tinkscape\t矢量绘图\n"
                    + "blender\tblender\t3D 建模（apt 系）\n"
                    + "vlc\tvlc\t媒体播放器\n"
                    + "audacity\taudacity\t音频编辑\n"
                    + "evince\tevince\t文档查看器\n"
                    + "file-roller\tfile-roller\t归档管理器\n"
                    + "geany\tgeany\t代码编辑器\n"
                    + "code\tgeany\tVS Code 只有 snap 版，改用 Geany\n"
                    + "git\tgit\t版本控制\n"
                    + "python\tpython3-pip\tPython 包管理\n"
                    + "remmina\tremmina\t远程桌面\n"
                    + "synaptic\tsynaptic\t图形化包管理器\n"
                    + "onboard\tonboard\t屏幕虚拟键盘\n"
                    + "fcitx5\tfcitx5 fcitx5-chinese-addons\t中文输入法\n"
                    + "screenshooter\txfce4-screenshooter\t截图工具\n"
                    + "calculator\tgalculator\t计算器\n";

    /** 装完软件后重建桌面图标：存在才建，避免死图标 */
    private static final String REFRESH_ICONS_SH =
            "#!/bin/bash\n"
                    + "DESK=/root/Desktop\n"
                    + "mkdir -p \"$DESK\"\n"
                    + "icon_ok() { cut -f1 /tmp/.lbicon-map 2>/dev/null | grep -qx \"$1\"; }\n"
                    + "icon_path() { _l=$(awk -F'\\t' -v n=\"$1\" '$1==n {print $2}' /tmp/.lbicon-map 2>/dev/null)\n"
                    + "  _s=$(printf '%s\\n' \"$_l\" | grep -m1 '\\.svg$')\n"
                    + "  [ -n \"$_s\" ] || _s=$(printf '%s\\n' \"$_l\" | head -1)\n"
                    + "  printf '%s' \"$_s\"\n"
                    + "}\n"
                    // 1.33.6：这行以前是 while read 逐行回写 —— 在 proot 里每个文件都要走一次 ptrace，
                    // 图标主题里几万个 png/svg 过一遍要三分钟以上，桌面就一直卡在「启动桌面服务」。
                    // 改成 find | grep | awk | sort 一条管道（4 个进程），并且一天内不再重建。
                    + "if [ ! -s /tmp/.lbicon-map ] || [ -n \"$(find /tmp/.lbicon-map -mtime +1 2>/dev/null)\" ]; then\n"
                    + "  find /usr/share/icons /usr/share/pixmaps -type f \\( -name '*.svg' -o -name '*.png' \\) "
                    + "2>/dev/null | grep -E 'scalable|/(48|64|96|128|256)x' "
                    + "| awk '{ n=$0; sub(/^.*\\//,\"\",n); sub(/\\..*$/,\"\",n); print n \"\\t\" $0 }' "
                    + "| sort -u > /tmp/.lbicon-map.tmp\n"
                    + "  mv -f /tmp/.lbicon-map.tmp /tmp/.lbicon-map\n"
                    + "fi\n"
                    + "mk() {\n"
                    + "  [ -x \"$3\" ] || return 0\n"
                    + "  _ic=\"\"\n"
                    // 1.33.0：与 start-desktop.sh 的 mk_icon 一致 —— 优先用 App 自带图标（第 4 个参数）
                    + "  if [ -n \"$4\" ] && [ -f \"/root/.config/linuxbox/icons/$4\" ]; then\n"
                    + "    _ic=\"/root/.config/linuxbox/icons/$4\"\n"
                    + "  fi\n"
                    + "  if [ -z \"$_ic\" ]; then\n"
                    + "    for _c in $2; do icon_ok \"$_c\" && { _ic=\"$_c\"; break; }; done\n"
                    + "    [ -n \"$_ic\" ] || _ic=application-x-executable\n"
                    + "    _p=$(icon_path \"$_ic\")\n"
                    + "    [ -n \"$_p\" ] && _ic=\"$_p\"\n"
                    + "  fi\n"
                    + "  printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\nName=%s\\nExec=%s\\n"
                    + "Icon=%s\\nTerminal=false\\nCategories=Utility;\\nX-LinuxBox=1\\n' "
                    + "\"$1\" \"$3\" \"$_ic\" > \"$DESK/$1.desktop\"\n"
                    + "  chmod +x \"$DESK/$1.desktop\" 2>/dev/null\n"
                    + "  gio set \"$DESK/$1.desktop\" metadata::trusted true 2>/dev/null\n"
                    + "}\n"
                    + "mk 终端 \"xterm xterm-color terminal gnome-terminal\" /usr/bin/xterm dock-term.png\n"
                    + "mk 文件 \"folder folder-open\" /root/files.sh dock-files.png\n"
                    + "mk 文字处理 libreoffice-writer /usr/bin/libreoffice\n"
                    + "mk 电子表格 libreoffice-calc /usr/bin/libreoffice\n"
                    + "mk 图像编辑 gimp /usr/bin/gimp\n"
                    + "mk 视频播放 vlc /usr/bin/vlc\n"
                    // 1.15.2：没有任何浏览器引擎时不建「浏览器」图标（否则点了只会报错，属于死图标）
                    + "hasb() { for p in /usr/bin/falkon /usr/bin/chromium /usr/bin/chromium-browser /usr/bin/google-chrome-stable"
                    + " /usr/bin/epiphany-browser /usr/bin/firefox /usr/lib/firefox/firefox; do"
                    + " [ -x \"$p\" ] && return 0; done; return 1; }\n"
                    + "if hasb; then mk 浏览器 web-browser /root/browser.sh dock-web.png; else rm -f \"$DESK/浏览器.desktop\"; fi\n"
                    + "mk 计算器 galculator /usr/bin/galculator dock-calc.png\n"
                    + "mk 软件商城 system-software-install /root/store.sh dock-soft.png\n"
                    + "[ -x /opt/vscode/bin/code ] && mk 'VS Code' \"applications-development accessories-text-editor\" /root/vscode.sh dock-code.png\n"
                    // 1.14.0：Blender（Ubuntu / Mint 可装；装了才建图标，避免死图标）
                    + "[ -x /usr/bin/blender ] && mk 'Blender 3D' blender /root/blender.sh dock-blender.png\n"
                    + "[ -x /usr/bin/blender ] && [ -x /root/blender-init.sh ] && [ ! -f /root/.config/blender/5.0/config/userpref.blend ] && "
                    + "sh /root/blender-init.sh >/dev/null 2>&1\n"
                    // 1.35.0：ArtCraft Launcher（容器里用户自装）也在这里补快捷方式，装完软件刷新桌面不会丢
                    + "if [ -x /usr/local/bin/artcraft-launcher ]; then\n"
                    + "  _aci=/usr/share/icons/hicolor/256x256/apps/ai.storyteller.artcraft-launcher.png\n"
                    + "  [ -f \"$_aci\" ] || _aci=application-x-executable\n"
                    + "  printf '[Desktop Entry]\\nVersion=1.0\\nType=Application\\nName=ArtCraft\\n"
                    + "Exec=/usr/local/bin/artcraft-launcher\\nIcon=%s\\nTerminal=false\\n"
                    + "Categories=Utility;\\nX-LinuxBox=1\\n' \"$_aci\" > \"$DESK/ArtCraft.desktop\"\n"
                    + "  chmod +x \"$DESK/ArtCraft.desktop\" 2>/dev/null\n"
                    + "  gio set \"$DESK/ArtCraft.desktop\" metadata::trusted true 2>/dev/null\n"
                    + "else\n"
                    + "  rm -f \"$DESK/ArtCraft.desktop\"\n"
                    + "fi\n"
                    + "rm -f \"$DESK/软件中心.desktop\"\n"
                    + "rm -f \"$DESK/播放器.desktop\" \"$DESK/办公套件.desktop\"\n"
                    + "exit 0\n";

    /**
     * 直接写 xstartup 与 start-desktop.sh（rootfs 在应用私有目录，App 可直接写）。
     * xstartup 自身按 startxfce4 → xfce4-session → xterm 逐级兜底。
     */
    public void prepareDesktopScripts() {
        writeDesktopScripts(app, Config.flavor());
    }

    /**
     * 1.34.0（P4）：把 xstartup 与 start-desktop.sh 写到指定发行版的 rootfs（App 直接写，不启容器）。
     * 原 prepareDesktopScripts() 的逻辑原样搬到这里，只是 rootfs 由参数指定。
     */
    public static boolean writeDesktopScripts(Context ctx, OsFlavor flavor) {
        try {
            File rootfs = Config.rootfsDir(ctx, flavor);
            if (!rootfs.exists() || !Config.installed(ctx, flavor)) {
                return false;
            }

            // 两个位置都写：24.04 用 ~/.vnc，26.04 的 TigerVNC 1.14 用 ~/.config/tigervnc
            File legacyDir = new File(rootfs, "root/.vnc");
            File modernDir = new File(rootfs, "root/.config/tigervnc");
            if (!legacyDir.exists()) {
                legacyDir.mkdirs();
            }
            if (!modernDir.exists()) {
                modernDir.mkdirs();
            }
            for (File dir : new File[]{modernDir, legacyDir}) {
                File xstartup = new File(dir, "xstartup");
                writeFile(xstartup, XSTARTUP_SH, 0755);
            }

            File start = new File(rootfs, "root/start-desktop.sh");
            writeFile(start, START_DESKTOP_SH, 0755);

            File shm = new File(rootfs, "tmp/.X11-unix");
            if (!shm.exists()) {
                shm.mkdirs();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static final String DESKTOP_SCRIPT =
            "#!/bin/bash\n"
                    + "export DEBIAN_FRONTEND=noninteractive\n"
                    // 1.13.0：App 装桌面时会传 full / lite（不传按 lite，兼容旧的直接调用）
                    + "MODE=\"${1:-lite}\"\n"
                    + "echo \">>> 装法 MODE=$MODE（lite=精简版 / full=完整版）\"\n"
                    // ubuntu-base 精简镜像自带 path-exclude，会把所有 .mo 翻译文件丢掉，
                    // 导致界面永远是英文。必须在装桌面之前解开，否则要重装所有组件才能补回来
                    + "if [ -f /etc/dpkg/dpkg.cfg.d/excludes ]; then\n"
                    + "  sed -i 's|^path-exclude=/usr/share/locale|#path-exclude=/usr/share/locale|' "
                    + "/etc/dpkg/dpkg.cfg.d/excludes\n"
                    + "fi\n"
                    + "echo '>>> apt update'\n"
                    + "apt-get update || true\n"
                    + "echo '>>> 安装 XFCE4 + TigerVNC（体积较大，请耐心等待）'\n"
                    + "apt-get install -y --no-install-recommends xfce4 xfce4-session xfce4-terminal "
                    + "tigervnc-standalone-server tigervnc-common dbus-x11 thunar thunar-volman "
                    + "gvfs gvfs-backends xdg-utils shared-mime-info desktop-file-utils "
                    + "xfonts-base x11-xserver-utils xterm "
                    + "locales fonts-wqy-microhei fonts-wqy-zenhei fontconfig "
                    + "language-pack-zh-hans language-pack-zh-hans-base "
                    + "language-pack-gnome-zh-hans language-pack-gnome-zh-hans-base "
                    + "fonts-noto-cjk curl wget ca-certificates iputils-ping synaptic "
                    + "python3-gi gir1.2-gtk-3.0 libx11-6 "
                    + "|| exit 1\n"
                    + "if [ ! -x /usr/bin/vncserver ] && [ ! -x /usr/bin/Xvnc ]; then\n"
                    + "  echo '>>> dpkg 认为已装但 VNC 文件缺失，强制重装'\n"
                    + "  apt-get install -y --reinstall --no-install-recommends "
                    + "tigervnc-standalone-server tigervnc-common || exit 1\n"
                    + "fi\n"
                    + "if [ ! -x /usr/bin/startxfce4 ] && [ ! -x /usr/bin/xfce4-session ]; then\n"
                    + "  echo '>>> dpkg 认为已装但 XFCE 文件缺失，强制重装'\n"
                    + "  apt-get install -y --reinstall --no-install-recommends xfce4 xfce4-session || exit 1\n"
                    + "fi\n"
                    + "mkdir -p /root/.vnc /tmp/.X11-unix\n"
                    + "chmod 1777 /tmp/.X11-unix\n"
                    // 中文：生成 zh_CN.UTF-8 并设为默认，桌面与终端都会跟着变中文
                    + "if [ -f /etc/locale.gen ]; then\n"
                    + "  sed -i 's/^# *zh_CN.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen\n"
                    + "  grep -q '^zh_CN.UTF-8' /etc/locale.gen || echo 'zh_CN.UTF-8 UTF-8' >> /etc/locale.gen\n"
                    + "  locale-gen >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "printf 'LANG=zh_CN.UTF-8\\nLANGUAGE=zh_CN:zh\\nLC_ALL=zh_CN.UTF-8\\n' > /etc/default/locale\n"
                    + "mkdir -p /root/.config/gtk-3.0 /root/.config/xfce4\n"
                    + "printf '[Settings]\\ngtk-theme-name=Adwaita\\ngtk-icon-theme-name=Adwaita\\n"
                    + "gtk-font-name=WenQuanYi Micro Hei 10\\ngtk-cursor-theme-name=Adwaita\\n' "
                    + "> /root/.config/gtk-3.0/settings.ini\n"
                    + "touch /root/.config/xfce4/.zh-ready2\n"
                    // 完整版：精简核心装完后再追加一整套常用软件（整包失败就退回逐个装，不让桌面安装整体失败）
                    + "if [ \"$MODE\" = \"full\" ]; then\n"
                    + "  echo '>>> 完整版：追加安装常用软件（浏览器 / 办公 / 图像 / 影音 / 输入法 / 开发）'\n"
                    + "  EXTRA=\"" + Config.FULL_APT_PKGS + "\"\n"
                    + "  if ! apt-get install -y --no-install-recommends $EXTRA; then\n"
                    + "    echo '! 整包安装有失败，改为逐个安装，每个失败重试 2 次'\n"
                    + "    for p in $EXTRA; do\n"
                    + "      if dpkg -s $p >/dev/null 2>&1; then continue; fi\n"
                    + "      ok=''; for t in 1 2; do if apt-get install -y --no-install-recommends $p; then ok=1; break; fi; echo \"  ! $p 第 $t 次没装上，3 秒后重试…\"; sleep 3; done\n"
                    + "      [ -n \"$ok\" ] || echo \"  ! 跳过 $p（2 次都没装上）\"\n"
                    + "    done\n"
                    + "  fi\n"
                    + "  echo '>>> 完整版附加软件处理完毕'\n"
                    + "fi\n"
                    + "echo DESKTOP_OK\n";

    /**
     * Linux Mint（arm64）：Mint 官方只有 amd64，这里用它的上游 Ubuntu 24.04 基座，
     * 包管理与 Mint 一致（apt + noble 系源），视觉补 Mint-Y/Mint 系列主题包
     * （源里有就装，没有就用 Mint 绿强调色 + 壁纸兜底，不影响可用性）。
     */
    private static final String MINT_DESKTOP_SCRIPT =
            "#!/bin/bash\n"
                    + "export DEBIAN_FRONTEND=noninteractive\n"
                    + "MODE=\"${1:-lite}\"\n"
                    + "echo \">>> 装法 MODE=$MODE（lite=精简版 / full=完整版）\"\n"
                    + "if [ -f /etc/dpkg/dpkg.cfg.d/excludes ]; then\n"
                    + "  sed -i 's|^path-exclude=/usr/share/locale|#path-exclude=/usr/share/locale|' "
                    + "/etc/dpkg/dpkg.cfg.d/excludes\n"
                    + "fi\n"
                    + "echo '>>> apt update（noble 源）'\n"
                    + "apt-get update || true\n"
                    + "echo '>>> 安装 XFCE4 + TigerVNC'\n"
                    + "apt-get install -y --no-install-recommends xfce4 xfce4-session "
                    + "tigervnc-standalone-server tigervnc-common dbus-x11 thunar thunar-volman "
                    + "gvfs gvfs-backends xdg-utils shared-mime-info desktop-file-utils "
                    + "xfonts-base x11-xserver-utils xterm "
                    + "locales fonts-wqy-microhei fonts-wqy-zenhei fontconfig "
                    + "language-pack-zh-hans language-pack-zh-hans-base "
                    + "language-pack-gnome-zh-hans language-pack-gnome-zh-hans-base "
                    + "fonts-noto-cjk curl wget ca-certificates iputils-ping synaptic "
                    + "python3-gi gir1.2-gtk-3.0 libx11-6 "
                    + "|| exit 1\n"
                    + "echo '>>> 补装 Mint 视觉（源里有就装）'\n"
                    + "apt-get install -y --no-install-recommends "
                    + "mint-y-icons mint-themes mint-artwork mint-x-icons 2>/dev/null | tail -3 || true\n"
                    + "if [ ! -x /usr/bin/vncserver ] && [ ! -x /usr/bin/Xvnc ]; then\n"
                    + "  apt-get install -y --reinstall --no-install-recommends "
                    + "tigervnc-standalone-server tigervnc-common || exit 1\n"
                    + "fi\n"
                    + "if [ ! -x /usr/bin/startxfce4 ] && [ ! -x /usr/bin/xfce4-session ]; then\n"
                    + "  apt-get install -y --reinstall --no-install-recommends xfce4 xfce4-session || exit 1\n"
                    + "fi\n"
                    + "mkdir -p /root/.vnc /tmp/.X11-unix\n"
                    + "chmod 1777 /tmp/.X11-unix\n"
                    + "if [ -f /etc/locale.gen ]; then\n"
                    + "  sed -i 's/^# *zh_CN.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen\n"
                    + "  grep -q '^zh_CN.UTF-8' /etc/locale.gen || echo 'zh_CN.UTF-8 UTF-8' >> /etc/locale.gen\n"
                    + "  locale-gen >/dev/null 2>&1 || true\n"
                    + "fi\n"
                    + "printf 'LANG=zh_CN.UTF-8\\nLANGUAGE=zh_CN:zh\\nLC_ALL=zh_CN.UTF-8\\n' > /etc/default/locale\n"
                    + "mkdir -p /root/.config/gtk-3.0 /root/.config/xfce4\n"
                    + "printf '[Settings]\\ngtk-theme-name=Mint-Y-Aqua\\ngtk-icon-theme-name=Mint-Y\\n"
                    + "gtk-font-name=Noto Sans CJK SC 10\\ngtk-cursor-theme-name=Adwaita\\n' "
                    + "> /root/.config/gtk-3.0/settings.ini\n"
                    + "touch /root/.config/xfce4/.zh-ready2\n"
                    + "if [ \"$MODE\" = \"full\" ]; then\n"
                    + "  echo '>>> 完整版：追加安装常用软件（浏览器 / 办公 / 图像 / 影音 / 输入法 / 开发）'\n"
                    + "  EXTRA=\"" + Config.FULL_APT_PKGS + "\"\n"
                    + "  if ! apt-get install -y --no-install-recommends $EXTRA; then\n"
                    + "    echo '! 整包安装有失败，改为逐个安装，每个失败重试 2 次'\n"
                    + "    for p in $EXTRA; do\n"
                    + "      if dpkg -s $p >/dev/null 2>&1; then continue; fi\n"
                    + "      ok=''; for t in 1 2; do if apt-get install -y --no-install-recommends $p; then ok=1; break; fi; echo \"  ! $p 第 $t 次没装上，3 秒后重试…\"; sleep 3; done\n"
                    + "      [ -n \"$ok\" ] || echo \"  ! 跳过 $p（2 次都没装上）\"\n"
                    + "    done\n"
                    + "  fi\n"
                    + "  echo '>>> 完整版附加软件处理完毕'\n"
                    + "fi\n"
                    + "echo DESKTOP_OK\n";

    /**
     * CachyOS（arm64）：官方只有 x86_64-v3 镜像，这里用 Arch Linux ARM 基座，
     * pacman 生态与 CachyOS 一致，视觉用 CachyOS 青蓝强调色 + 壁纸。
     */
    private static final String CACHY_DESKTOP_SCRIPT =
            "#!/bin/bash\n"
                    + "export LANG=C.UTF-8\n"
                    + "MODE=\"${1:-lite}\"\n"
                    + "echo \">>> 装法 MODE=$MODE（lite=精简版 / full=完整版）\"\n"
                    + "echo '>>> 初始化 pacman 密钥环（首次较慢）'\n"
                    + "pacman-key --init >/dev/null 2>&1 || true\n"
                    // 1.13.0：上次安装被打断（切后台被系统杀）会留下 db.lck，pacman 会一直报 unable to lock database
                    + "if [ -f /var/lib/pacman/db.lck ] && ! pgrep -x pacman >/dev/null 2>&1; then\n"
                    + "  rm -f /var/lib/pacman/db.lck; echo '>>> 已清理上次残留的 pacman 锁'\n"
                    + "fi\n"
                    // 1.13.0：上次没下完的 .part 残包会让 pacman 报 “could not find package in cache”，先清掉
                    + "if ls /var/cache/pacman/pkg/*.part >/dev/null 2>&1; then\n"
                    + "  rm -f /var/cache/pacman/pkg/*.part; echo '>>> 已清理上次没下完的 .part 残包'\n"
                    + "fi\n"
                    // 1.13.0：sjtug 镜像在平板上实测反复 TLS 中断（Unexpected TLS EOF / bad decrypt），挪到最后
                    + "if grep -q '^Server = .*sjtug' /etc/pacman.d/mirrorlist 2>/dev/null; then\n"
                    + "  sed -i '/sjtug/s/^/#/' /etc/pacman.d/mirrorlist\n"
                    + "  echo '>>> 已停用连接不稳的 sjtug 镜像，下载走清华 / 中科大'\n"
                    + "fi\n"
                    + "pacman-key --populate archlinuxarm >/dev/null 2>&1 "
                    + "|| pacman-key --populate archlinux >/dev/null 2>&1 || true\n"
                    + "echo '>>> pacman -Syu（滚动到最新）'\n"
                    // 不升级内核：proot 里跑不到内核，且 mkinitcpio 钩子会失败拖住整个安装
                    + "pacman -Syu --noconfirm --ignore linux-aarch64,linux-firmware "
                    + "|| echo '! 升级阶段有告警，继续安装桌面'\n"
                    + "echo '>>> 安装 XFCE4 + TigerVNC + 中文字体'\n"
                    + "pacman -S --noconfirm --needed xfce4 xfce4-goodies thunar thunar-volman gvfs "
                    + "xdg-utils shared-mime-info desktop-file-utils tigervnc xterm dbus "
                    + "noto-fonts-cjk ttf-dejavu xorg-xrdb xorg-xsetroot xorg-xrandr "
                    + "glib2 gtk3 adwaita-icon-theme hicolor-icon-theme || exit 1\n"
                    + "if [ ! -x /usr/bin/vncserver ] && [ ! -x /usr/bin/Xvnc ]; then\n"
                    + "  echo '>>> VNC 文件缺失，重装 tigervnc'\n"
                    + "  pacman -S --noconfirm tigervnc || exit 1\n"
                    + "fi\n"
                    + "mkdir -p /root/.vnc /tmp/.X11-unix\n"
                    + "chmod 1777 /tmp/.X11-unix\n"
                    + "sed -i 's/^# *zh_CN.UTF-8/zh_CN.UTF-8/' /etc/locale.gen 2>/dev/null || true\n"
                    + "grep -q '^zh_CN.UTF-8' /etc/locale.gen 2>/dev/null "
                    + "|| echo 'zh_CN.UTF-8 UTF-8' >> /etc/locale.gen\n"
                    + "locale-gen >/dev/null 2>&1 || true\n"
                    + "printf 'LANG=zh_CN.UTF-8\\n' > /etc/locale.conf\n"
                    + "mkdir -p /root/.config/gtk-3.0 /root/.config/xfce4\n"
                    + "printf '[Settings]\\ngtk-theme-name=Adwaita-dark\\ngtk-icon-theme-name=Adwaita\\n"
                    + "gtk-font-name=Noto Sans CJK SC 10\\ngtk-application-prefer-dark-theme=true\\n' "
                    + "> /root/.config/gtk-3.0/settings.ini\n"
                    + "touch /root/.config/xfce4/.zh-ready2\n"
                    + "if [ \"$MODE\" = \"full\" ]; then\n"
                    + "  echo '>>> 完整版：追加安装常用软件（浏览器 / 办公 / 图像 / 影音 / 输入法 / 开发）'\n"
                    + "  EXTRA=\"" + Config.FULL_ARCH_PKGS + "\"\n"
                    // 先只下载（失败就清残包重试），几十个包一次下时个别包 TLS 中断不至于拖垮整批
                    + "  for t in 1 2 3; do\n"
                    + "    pacman -Sw --noconfirm --needed $EXTRA </dev/null && break\n"
                    + "    rm -f /var/cache/pacman/pkg/*.part; echo '  ! 下载有中断，清掉残包重试…'; sleep 3\n"
                    + "  done\n"
                    + "  if ! pacman -S --noconfirm --needed $EXTRA </dev/null; then\n"
                    + "    echo '! 整包安装有失败，改为逐个安装'\n"
                    + "    for p in $EXTRA; do\n"
                    + "      if pacman -Q $p >/dev/null 2>&1; then continue; fi\n"
                    + "      ok=''\n"
                    + "      for t in 1 2 3; do\n"
                    + "        rm -f /var/cache/pacman/pkg/*.part\n"
                    + "        pacman -Sw --noconfirm --needed $p </dev/null >/dev/null 2>&1\n"
                    + "        if [ $t -eq 1 ]; then\n"
                    + "          pacman -S --noconfirm --needed $p </dev/null && { ok=1; break; }\n"
                    + "        else\n"
                    + "          pacman -S --noconfirm --needed --overwrite '*' $p </dev/null && { echo \"  ! $p 已用 --overwrite 装上（解了文件冲突）\"; ok=1; break; }\n"
                    + "        fi\n"
                    + "        echo \"  ! $p 第 $t 次没装上，3 秒后重试…\"; sleep 3\n"
                    + "      done\n"
                    + "      [ -n \"$ok\" ] || echo \"  ! 跳过 $p（3 次都没装上）\"\n"
                    + "    done\n"
                    + "  fi\n"
                    + "  echo '>>> 完整版附加软件处理完毕'\n"
                    + "fi\n"
                    + "echo DESKTOP_OK\n";
}
