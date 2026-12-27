package com.linuxbox.app;

import android.content.Context;
import android.media.AudioManager;
import android.os.BatteryManager;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 1.25.0：把平板的真实状态递给 Linux 顶栏。
 *
 * 顶栏是容器里的一个 Python 进程（menubar.py），它读不到安卓的 BatteryManager，
 * 所以在 proot 里跑 100 次 `upower` 也只会得到"没有电池"。
 * 这里由 App 侧定期把电量 / 充电 / 音量写成一个小文件（容器内路径 ~/.cache/linuxbox/status），
 * menubar.py 每秒读一次就显示出来了 —— 比在容器里装 upower / acpi 可靠得多（proot 下那些都拿不到 sysfs）。
 */
public final class StatusBridge {

    private StatusBridge() {
    }

    /** 容器内的 ~/.cache/linuxbox/status 对应的宿主路径 */
    public static File file(Context c) {
        return new File(new File(Config.rootfsDir(c), "root/.cache/linuxbox"), "status");
    }

    public static void publish(Context c) {
        int pct = -1;
        boolean charging = false;
        try {
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                int st = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS);
                charging = st == BatteryManager.BATTERY_STATUS_CHARGING
                        || st == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Throwable ignored) {
        }
        int vol = -1;
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                vol = max > 0 ? cur * 100 / max : -1;
            }
        } catch (Throwable ignored) {
        }
        String body = "battery=" + pct + "\ncharging=" + (charging ? 1 : 0) + "\nvolume=" + vol + "\n";
        File f = file(c);
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(body.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
