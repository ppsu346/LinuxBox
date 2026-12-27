package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.installer.PackageManagerCheck;
import com.linuxbox.app.installer.SystemIntegrity;

import java.io.File;

/**
 * Ubuntu 26.04 LTS（resolute，apt）。
 *
 * 与其它两套的核心差异：
 *   - 镜像栈把 glycin 换回经典 gdk-pixbuf 2.42（安装时 applyClassicPixbuf），这里核对它是否就位；
 *   - 桌面核心包含 xfce4-terminal（Mint 脚本没有）；
 *   - 完整版额外软件走 Config.FULL_APT_PKGS。
 */
public final class UbuntuAdapter extends BaseDistroAdapter {

    public static final String ID = "ubuntu";

    /** 与 Installer.DESKTOP_SCRIPT / MINT 脚本共用的 apt 核心依赖（Mint 多一层 Mint 视觉包） */
    static final String[] APT_CORE = {
            "xfce4", "xfce4-session", "xfce4-terminal",
            "tigervnc-standalone-server", "tigervnc-common", "dbus-x11",
            "thunar", "thunar-volman", "gvfs", "gvfs-backends",
            "xdg-utils", "shared-mime-info", "desktop-file-utils",
            "xfonts-base", "x11-xserver-utils", "xterm",
            "locales", "fonts-wqy-microhei", "fonts-wqy-zenhei", "fontconfig",
            "language-pack-zh-hans", "language-pack-zh-hans-base",
            "language-pack-gnome-zh-hans", "language-pack-gnome-zh-hans-base",
            "fonts-noto-cjk", "curl", "wget", "ca-certificates",
            "iputils-ping", "synaptic", "python3-gi", "gir1.2-gtk-3.0", "libx11-6"
    };

    public UbuntuAdapter() {
        super(OsFlavor.UBUNTU, ubuntuProfile());
    }

    /** 1.35.0（INS-003）：Ubuntu 的六项统一元数据（apt 系） */
    private static DistroProfile ubuntuProfile() {
        return new DistroProfile(
                ID, "apt",
                "runtime → image → sources → user → desktop → verify",
                "var/lib/dpkg/status + var/lib/dpkg/info/*.list（dpkg 本地数据库）",
                "etc/apt/sources.list.d/ubuntu.sources",
                Config.APT_MIRRORS[0][1],
                "root 环境(/root/.bashrc, /etc/profile.d/linuxbox.sh) + APT::Sandbox::User root",
                "bash /root/start-desktop.sh",
                "SystemIntegrity.check + PackageManagerCheck(apt/dpkg 锁与状态)",
                new String[]{"var/lib/dpkg/lock-frontend", "var/lib/dpkg/lock",
                        "var/cache/apt/archives/lock", "var/lib/apt/lists/lock"});
    }

    @Override
    public String getPackageManager() {
        return "apt";
    }

    @Override
    public boolean checkPackage(Context c, String pkg) {
        // dpkg 的 .list 是「包已安装」的可靠落盘证据；纯文件检查，不用起 proot
        return new File(Config.rootfsDir(c, flavor), "var/lib/dpkg/info/" + pkg + ".list").exists();
    }

    @Override
    protected void addFlavorChecks(Context c, SystemIntegrity.Report r) {
        File rootfs = Config.rootfsDir(c, flavor);
        // 经典 gdk-pixbuf：26.04 自带 glycin 在 proot 下无法 fork bwrap 沙箱，必须换成 2.42
        File pixbuf = new File(rootfs, "usr/lib/aarch64-linux-gnu/libgdk_pixbuf-2.0.so.0");
        boolean classic = pixbuf.exists() && !pixbuf.getAbsolutePath().contains("/glycin/");
        addRootfsItem(r, "ubuntu-pixbuf", "图像解码栈（经典 gdk-pixbuf）",
                classic ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                classic ? "已替换为经典 gdk-pixbuf 2.42" : "未检测到经典 gdk-pixbuf（26.04 上图像解码可能失败，可重装系统修复）");
        // apt 源套件是否指向 resolute
        File src = new File(rootfs, "etc/apt/sources.list");
        if (src.exists()) {
            boolean resolute = readSmall(src).contains("resolute");
            addRootfsItem(r, "ubuntu-suite", "apt 源套件",
                    resolute ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                    resolute ? "resolute（26.04）" : "未发现 resolute 套件（可能仍在使用旧源）");
        }
    }

    @Override
    public String[] getDesktopDependencies() {
        return APT_CORE;
    }

    @Override
    public String buildInstallCommand(String pkgs, int total) {
        return "export DEBIAN_FRONTEND=noninteractive\n"
                + "apt-get update -qq 2>&1 | tail -2\n"
                + "apt-get install -y --no-install-recommends " + pkgs + "\n"
                + "rc=$?\n"
                + "bash /root/linuxbox-refresh-desktop.sh >/dev/null 2>&1\n"
                + "echo \"APT_RC=$rc\"\n"
                + "exit $rc\n";
    }

    private static String readSmall(File f) {
        try {
            if (!f.exists() || f.length() > 65536) {
                return "";
            }
            byte[] buf = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            int n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) {
                off += n;
            }
            in.close();
            return new String(buf, 0, off, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
