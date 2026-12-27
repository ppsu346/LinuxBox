package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.Installer;
import com.linuxbox.app.OsFlavor;
import com.linuxbox.app.installer.PackageManagerCheck;
import com.linuxbox.app.installer.SystemIntegrity;

import java.io.File;

/**
 * 适配器公共实现：子类只改「有差异的那几项」（桌面依赖、额外检查、命令模板）。
 */
abstract class BaseDistroAdapter implements DistroAdapter {

    protected final OsFlavor flavor;

    BaseDistroAdapter(OsFlavor flavor) {
        this.flavor = flavor;
    }

    @Override
    public String flavorId() {
        return flavor.id;
    }

    @Override
    public SystemIntegrity.Report checkSystem(Context c) {
        SystemIntegrity.Report r = SystemIntegrity.check(c, flavor);
        addFlavorChecks(c, r);
        return r;
    }

    /** 子类追加本发行版特有检查项（默认无） */
    protected void addFlavorChecks(Context c, SystemIntegrity.Report r) {
    }

    @Override
    public void installPackage(Context c, Installer.Callback cb, String pkgs, String label) {
        Installer inst = new Installer(c, cb);
        inst.installSoftware(pkgs, label, cb);
    }

    @Override
    public SystemIntegrity.RepairResult repairPackageManager(Context c, SystemIntegrity.Sink sink, boolean deep) {
        return deep ? SystemIntegrity.repairSafe(c, flavor, sink)
                : SystemIntegrity.repairStaleLocks(c, flavor, sink);
    }

    @Override
    public boolean prepareDesktop(Context c) {
        File rootfs = Config.rootfsDir(c, flavor);
        if (!rootfs.isDirectory()) {
            return false;
        }
        try {
            Installer.ensureAppLayerFor(c, flavor);
            return Installer.writeDesktopScripts(c, flavor);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String[] getFullDesktopDependencies() {
        String s = flavor.isApt() ? Config.FULL_APT_PKGS : Config.FULL_ARCH_PKGS;
        return split(s);
    }

    protected static String[] split(String s) {
        if (s == null || s.trim().isEmpty()) {
            return new String[0];
        }
        String[] parts = s.trim().split("\\s+");
        return parts;
    }

    protected static void addRootfsItem(SystemIntegrity.Report r, String key, String name, int level, String detail) {
        r.items.add(new PackageManagerCheck.Item(key, name, level, detail));
    }
}
