package com.linuxbox.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 1.17.0：Android 与 Linux 桌面之间的剪贴板桥。
 *
 * 不走 VNC 的 cut-text：RFB 那条消息只认 Latin-1，中文送进去就是问号（1.11.0 的老「粘贴」
 * 就是这样）。这里改成「文件 + X 选区」：
 *   App 剪贴板 → /root/.clipboard/in.txt（UTF-8）→ 容器里的 linuxbox-clipd.py 读到变化就用
 *   xclip 把内容放进 X 的 CLIPBOARD 选区 → 桌面里 Ctrl+V 粘出来的是原文，中文/emoji 都对。
 *   反方向：跑一次 xclip -o 拿回 X 选区，再写进 Android 剪贴板。
 */
public class ClipBridge {

    private ClipBridge() {
    }

    private static File dir(Context c) {
        return new File(Config.rootfsDir(c), "root/.clipboard");
    }

    private static File inFile(Context c) {
        return new File(dir(c), "in.txt");
    }

    private static File sigFile(Context c) {
        return new File(dir(c), "in.sig");
    }

    /** 平板 → Linux：落文件再敲一下信号文件，常驻的 clipd 会接手 */
    public static boolean send(Context c, String text) {
        try {
            File d = dir(c);
            if (!d.exists()) {
                d.mkdirs();
            }
            FileOutputStream fo = new FileOutputStream(inFile(c));
            fo.write(text.getBytes("UTF-8"));
            fo.close();
            // 内容相同也要重新触发一次：clipd 盯的是信号文件的 mtime
            FileOutputStream so = new FileOutputStream(sigFile(c));
            so.write((System.currentTimeMillis() + "\n").getBytes("UTF-8"));
            so.close();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Linux → 平板：跑一次 xclip -o 取回 X 剪贴板（阻塞几秒，须在后台线程） */
    public static String read(Context c) {
        try {
            String out = ProotShell.runForOutput(c,
                    "export DISPLAY=:1; xclip -selection clipboard -o 2>/dev/null", 20000);
            if (out == null) {
                return "";
            }
            // xclip 会原样吐出内容，末尾常带一个换行
            while (out.endsWith("\n") || out.endsWith("\r")) {
                out = out.substring(0, out.length() - 1);
            }
            return out;
        } catch (Throwable t) {
            return "";
        }
    }

    /** Android 剪贴板当前文字（Android 10+ 只有前台应用能读，这里正是前台） */
    public static String androidGet(Context c) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return "";
            }
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) {
                return "";
            }
            CharSequence s = d.getItemAt(0).coerceToText(c);
            return s == null ? "" : s.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public static void androidSet(Context c, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("掌上Linux", text));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 应用层公共目录是不是真的能读写。
     * 只信探针，不信权限名：HyperOS 上 MANAGE_EXTERNAL_STORAGE 的 app-op 已经是 allow，
     * 但 Environment.isExternalStorageManager() 依旧报 false（这一版把它当"不可变更权限"处理），
     * 照它判断会一直提示"去授权"，实际早就通了。所以真去写一个文件，写得进去就算通。
     */
    public static boolean storageOk() {
        String[] probes = {"/storage/emulated/0/Download", "/storage/emulated/0"};
        for (String dir : probes) {
            File probe = new File(dir, ".linuxbox-probe");
            try {
                FileOutputStream fo = new FileOutputStream(probe);
                fo.write("ok".getBytes());
                fo.close();
                probe.delete();
                return true;
            } catch (Throwable ignored) {
            }
        }
        // 探针写不进去时再看系统开关的状态，避免把"只读可见"误判成可用
        try {
            Object r = Class.forName("android.os.Environment")
                    .getMethod("isExternalStorageManager").invoke(null);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
