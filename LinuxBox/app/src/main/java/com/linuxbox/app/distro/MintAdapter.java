package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.installer.PackageManagerCheck;
import com.linuxbox.app.installer.SystemIntegrity;

import java.io.File;

/**
 * Linux Mint 22 · Wilma（arm64 用上游 Ubuntu 24.04 基座，apt / noble 源 + Mint 视觉）。
 *
 * 与 Ubuntu 的差异集中在：
 *   - 桌面核心不含 xfce4-terminal（Mint 脚本原文如此），多一步「Mint 视觉包尽量装」；
 *   - 主题为 Mint-Y-Aqua / Mint-Y（源里没有主题包时走备用配色与壁纸，不应算失败）；
 *   - 完整版同样走 Config.FULL_APT_PKGS。
 */
public final class MintAdapter extends BaseDistroAdapter {

    public static final String ID = "mint";

    /** Mint 视觉包（setup-desktop.sh 里「源里有就装」）
     *  —— 注意：Mint 官方 arm64 只有上游 Ubuntu 24.04 源，这些包名在 Ubuntu 源里不存在，
     *  所以它们只是「尝试安装」，检查时缺失只算告警不算失败。 */
    private static final String[] MINT_VISUAL = {"mint-y-icons", "mint-themes", "mint-artwork", "mint-x-icons"};

    public MintAdapter() {
        super(OsFlavor.MINT, mintProfile());
    }

    /** 1.35.0（INS-003）：Mint 的六项统一元数据（apt 系，noble 基座 + Mint 视觉） */
    private static DistroProfile mintProfile() {
        return new DistroProfile(
                ID, "apt",
                "runtime → image → sources → user → desktop → verify",
                "var/lib/dpkg/status + var/lib/dpkg/info/*.list（dpkg 本地数据库）",
                "etc/apt/sources.list.d/ubuntu.sources",
                Config.APT_MIRRORS[0][1],
                "root 环境(/root/.bashrc, /etc/profile.d/linuxbox.sh) + APT::Sandbox::User root + Mint-Y 主题配置",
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
        return new File(Config.rootfsDir(c, flavor), "var/lib/dpkg/info/" + pkg + ".list").exists();
    }

    @Override
    protected void addFlavorChecks(Context c, SystemIntegrity.Report r) {
        File rootfs = Config.rootfsDir(c, flavor);
        // Mint 视觉是否落到 rootfs（gtk 主题配置）
        File gtk = new File(rootfs, "root/.config/gtk-3.0/settings.ini");
        boolean mintTheme = false;
        if (gtk.exists()) {
            try {
                byte[] buf = new byte[(int) Math.min(Integer.MAX_VALUE, gtk.length())];
                java.io.FileInputStream in = new java.io.FileInputStream(gtk);
                int off = 0;
                int n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) {
                    off += n;
                }
                in.close();
                mintTheme = new String(buf, 0, off, "UTF-8").contains("Mint-Y");
            } catch (Exception ignored) {
            }
        }
        addRootfsItem(r, "mint-theme", "Mint 视觉（GTK 主题）",
                mintTheme ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                mintTheme ? "gtk 主题指向 Mint-Y 系列" : "gtk 主题未指向 Mint-Y（可能仍用 Adwaita 备用配色）");
        // 套件代号 noble
        File src = new File(rootfs, "etc/apt/sources.list");
        if (src.exists()) {
            String t = readSmall(src);
            boolean noble = t.contains("noble");
            addRootfsItem(r, "mint-suite", "apt 源套件",
                    noble ? PackageManagerCheck.OK : PackageManagerCheck.WARN,
                    noble ? "noble（24.04）" : "未发现 noble 套件（apt 源可能被改动）");
        }
    }

    @Override
    public String[] getDesktopDependencies() {
        // 与 Ubuntu 的核心列表一致，但不含 xfce4-terminal（Mint 脚本未包含）
        String[] core = UbuntuAdapter.APT_CORE;
        String[] out = new String[core.length - 1];
        int j = 0;
        for (String p : core) {
            if (!"xfce4-terminal".equals(p)) {
                out[j++] = p;
            }
        }
        return out;
    }

    /** Mint 视觉包（可选，缺失不失败） */
    public String[] getOptionalDesktopPackages() {
        return MINT_VISUAL.clone();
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
