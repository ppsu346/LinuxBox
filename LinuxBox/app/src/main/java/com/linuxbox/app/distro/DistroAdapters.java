package com.linuxbox.app.distro;

import android.content.Context;

import com.linuxbox.app.Config;
import com.linuxbox.app.OsFlavor;

/**
 * 1.34.0（P4）：按发行版取适配器。调用方用这里的入口，不直接 new 具体适配器。
 */
public final class DistroAdapters {

    private static final DistroAdapter UBUNTU = new UbuntuAdapter();
    private static final DistroAdapter MINT = new MintAdapter();
    private static final DistroAdapter CACHY = new CachyOSAdapter();

    private DistroAdapters() {
    }

    public static DistroAdapter of(OsFlavor flavor) {
        if (flavor == null) {
            return UBUNTU;
        }
        if (OsFlavor.MINT.id.equals(flavor.id)) {
            return MINT;
        }
        if (OsFlavor.CACHY.id.equals(flavor.id)) {
            return CACHY;
        }
        return UBUNTU;
    }

    public static DistroAdapter of(String flavorId) {
        return of(OsFlavor.byId(flavorId));
    }

    /** 当前系统（Config.flavor）的适配器 */
    public static DistroAdapter current(Context c) {
        return of(Config.flavorId());
    }

    /** 1.35.0（INS-003）：三套适配器，供一致性自检遍历 */
    public static DistroAdapter[] all() {
        return new DistroAdapter[]{UBUNTU, MINT, CACHY};
    }
}
