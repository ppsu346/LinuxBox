package com.linuxbox.app;

import android.content.Context;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.BatteryManager;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 1.25.0：把平板的真实状态递给 Linux 顶栏。
 *
 * 顶栏是容器里的一个 Python 进程（menubar.py），它读不到安卓的 BatteryManager，
 * 所以在 proot 里跑 100 次 `upower` 也只会得到"没有电池"。
 * 这里由 App 侧定期把电量 / 充电 / 音量写成一个小文件（容器内路径 ~/.cache/linuxbox/status），
 * menubar.py 每秒读一次就显示出来了 —— 比在容器里装 upower / acpi 可靠得多（proot 下那些都拿不到 sysfs）。
 *
 * DS-016：状态文件升级到 HostBridge v2，额外给出宿主网络类型、设备名、接口版本与时间戳。
 * 这几个字段描述的是 **Android 宿主**，与 lds.status 采集的 Linux 容器状态明确区分；
 * 不写 SSID / 序列号等隐私信息，Linux 侧拿不到 Android 私有数据。
 */
public final class StatusBridge {

    /** 与 lds/integration/hostbridge.py 的 INTERFACE_VERSION 保持一致 */
    public static final int INTERFACE_VERSION = 2;

    private StatusBridge() {
    }

    /** 容器内的 ~/.cache/linuxbox/status 对应的宿主路径 */
    public static File file(Context c) {
        return new File(new File(Config.rootfsDir(c), "root/.cache/linuxbox"), "status");
    }

    private static String hostNetwork(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return "unknown";
            }
            NetworkInfo info = cm.getActiveNetworkInfo();
            if (info == null || !info.isConnected()) {
                return "offline";
            }
            int t = info.getType();
            if (t == ConnectivityManager.TYPE_WIFI) {
                return "wifi";
            }
            if (t == ConnectivityManager.TYPE_MOBILE) {
                return "cellular";
            }
            if (t == ConnectivityManager.TYPE_ETHERNET) {
                return "ethernet";
            }
            return "other";
        } catch (Throwable ignored) {
            return "unknown";
        }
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
        String device = Build.MODEL == null ? "" : Build.MODEL.replaceAll("[\\r\\n=|]", " ");
        if (device.length() > 64) {
            device = device.substring(0, 64);
        }
        String body = "interface=" + INTERFACE_VERSION + "\n"
                + "timestamp=" + (System.currentTimeMillis() / 1000L) + "\n"
                + "battery=" + pct + "\ncharging=" + (charging ? 1 : 0) + "\nvolume=" + vol + "\n"
                + "network=" + hostNetwork(c) + "\n"
                + "device=" + device + "\n";
        File f = file(c);
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        // 1.35.0-r1（JAVA-001）：临时文件写入后原子替换，避免 Linux 侧读到半截状态
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(body.getBytes("UTF-8"));
            out.flush();
            out.close();
            out = null;
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
