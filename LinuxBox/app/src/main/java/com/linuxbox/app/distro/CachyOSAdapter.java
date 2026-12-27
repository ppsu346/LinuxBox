package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.installer.PackageManagerCheck;
import com.linuxbox.app.installer.PackageProcesses;
import com.linuxbox.app.installer.SystemIntegrity;

import java.io.File;

/**
 * CachyOS（Arch 系；arm64 用 Arch Linux ARM 基座，pacman，青蓝视觉）。
 *
 * 与 apt 系的核心差异：
 *   - 包管理是 pacman：装包命令、已安装判断（/var/lib/pacman/local/<pkg>-<ver>）、
 *     「锁 / .part / sync 数据库」三类状态检查都在这里；
 *   - 修复只有「确认无 pacman 进程时清 db.lck 与 .part」，没有 dpkg --configure 等价物；
 *   - 桌面核心是 Arch 包名（xfce4-goodies / tigervnc / noto-fonts-cjk ...），不含 Blender；
 *   - 有密钥环（/etc/pacman.d/gnupg）与镜像列表这两个 Arch 特有检查。
 */
public final class CachyOSAdapter extends BaseDistroAdapter {

    public static final String ID = "cachy";

    private static final String[] ARCH_CORE = {
            "xfce4", "xfce4-goodies", "thunar", "thunar-volman", "gvfs",
            "xdg-utils", "shared-mime-info", "desktop-file-utils", "tigervnc",
            "xterm", "dbus", "noto-fonts-cjk", "ttf-dejavu",
            "xorg-xrdb", "xorg-xsetroot", "xorg-xrandr",
            "glib2", "gtk3", "adwaita-icon-theme", "hicolor-icon-theme"
    };

    public CachyOSAdapter() {
        super(OsFlavor.CACHY, cachyProfile());
    }

    /** 1.35.0（INS-003）：CachyOS 的六项统一元数据（pacman 系，绝不复用 apt 逻辑） */
    private static DistroProfile cachyProfile() {
        return new DistroProfile(
                ID, "pacman",
                "runtime → image → sources → user → desktop → verify",
                "var/lib/pacman/local/<pkg>-<ver> + var/lib/pacman/db.lck（pacman 本地数据库）",
                "etc/pacman.d/mirrorlist",
                Config.PACMAN_MIRRORS[0][1],
                "root 环境(/root/.bashrc, /etc/profile.d/linuxbox.sh) + pacman DisableSandbox + 移除 mkinitcpio 钩子",
                "bash /root/start-desktop.sh",
                "SystemIntegrity.check + PackageManagerCheck(pacman db.lck/.part/sync)",
                new String[]{"var/lib/pacman/db.lck"});
    }

    @Override
    public String getPackageManager() {
        return "pacman";
    }

    @Override
    public boolean checkPackage(Context c, String pkg) {
        File local = new File(Config.rootfsDir(c, flavor), "var/lib/pacman/local");
        String[] names = local.isDirectory() ? local.list() : null;
        if (names == null) {
            return false;
        }
        String prefix = pkg + "-";
        for (String n : names) {
            // pacman 本地库目录名是 <name>-<version>-<rel>，避免把 foo 命中到 foo-bar
            if (n.startsWith(prefix) && n.length() > prefix.length()
                    && Character.isDigit(n.charAt(prefix.length()))) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void addFlavorChecks(Context c, SystemIntegrity.Report r) {
        File rootfs = Config.rootfsDir(c, flavor);
        // 密钥环是否初始化（首次 pacman -Sy 前不存在属正常，作告警）
        File gnupg = new File(rootfs, "etc/pacman.d/gnupg/trustdb.gpg");
        addRootfsItem(r, "cachy-keyring", "pacman 密钥环",
                gnupg.exists() ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                gnupg.exists() ? "已初始化" : "尚未初始化（首次 pacman -Sy 前属正常）");
        File mirror = new File(rootfs, "etc/pacman.d/mirrorlist");
        boolean mirrorOk = mirror.exists() && mirror.length() > 64;
        addRootfsItem(r, "cachy-mirror", "pacman 镜像列表",
                mirrorOk ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                mirrorOk ? "mirrorlist 存在" : "mirrorlist 缺失或为空");
        // 有 db.lck 且检测到 pacman 进程时明确提醒不要动
        File lock = new File(rootfs, "var/lib/pacman/db.lck");
        if (lock.exists() && PackageProcesses.busy()) {
            addRootfsItem(r, "cachy-busy", "pacman 正在运行",
                    PackageManagerCheck.WARN, "检测到包管理进程，db.lck 保留，请等待其结束");
        }
    }

    @Override
    public SystemIntegrity.RepairResult repairPackageManager(Context c, SystemIntegrity.Sink sink, boolean deep) {
        // pacman 没有 dpkg --configure 等价操作，deep 与浅修复相同：先确认无 pacman 进程再清锁 / .part
        return SystemIntegrity.repairStaleLocks(c, flavor, sink);
    }

    @Override
    public String[] getDesktopDependencies() {
        return ARCH_CORE.clone();
    }

    @Override
    public String buildInstallCommand(String pkgs, int total) {
        return "pacman -Sy --noconfirm >/dev/null 2>&1\n"
                + "pacman -S --noconfirm --needed " + pkgs + "\n"
                + "rc=$?\n"
                + "bash /root/linuxbox-refresh-desktop.sh >/dev/null 2>&1\n"
                + "echo \"PACMAN_RC=$rc\"\n"
                + "exit $rc\n";
    }
}
