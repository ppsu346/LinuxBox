package com.linuxbox.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 1.18.0：文件过桥（平板 ↔ Linux）。
 *
 * 关键点：rootfs 在 App 私有目录里，App 进程本身对它有直接读写权限，
 * 所以传文件完全不用起 proot（起一个容器要好几秒，还容易卡在 pty 上）。
 * 平板那一侧走 SAF（系统文件选择器），不需要「所有文件访问权限」也能读；
 * 只有往平板 Download 写的时候才需要存储授权。
 */
public final class FileBridge {

    public interface Progress {
        void onProgress(long done, long total);
    }

    public interface Done {
        void onDone(boolean ok, String message);
    }

    private FileBridge() {
    }

    /** Linux 侧的收件箱：桌面「传入」图标点开就是这个目录 */
    public static File inbox(Context c) {
        File f = new File(Config.rootfsDir(c), "root/传入");
        if (!f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.mkdirs();
        }
        return f;
    }

    public static File tabletDownload(Context c) {
        File f = new File(Environment.getExternalStorageDirectory(), "Download");
        if (!f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.mkdirs();
        }
        return f;
    }

    /** SAF 给的 Uri 一般没有文件名，得查 OpenableColumns */
    public static String displayName(Context c, Uri uri, String fallback) {
        String name = null;
        ContentResolver cr = c.getContentResolver();
        Cursor cur = null;
        try {
            cur = cr.query(uri, null, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    name = cur.getString(i);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) {
                cur.close();
            }
        }
        if (name == null || name.trim().length() == 0) {
            name = uri.getLastPathSegment();
            if (name == null || name.trim().length() == 0) {
                name = fallback;
            }
        }
        return safeName(name);
    }

    public static long sizeOf(Context c, Uri uri) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri, null, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex(OpenableColumns.SIZE);
                if (i >= 0 && !cur.isNull(i)) {
                    return cur.getLong(i);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) {
                cur.close();
            }
        }
        return -1;
    }

    /** 文件名里不能带路径分隔符，顺手把控制字符也去掉 */
    private static String safeName(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch == '/' || ch == '\\' || ch == ':' || ch < 0x20) {
                sb.append('_');
            } else {
                sb.append(ch);
            }
        }
        String s = sb.toString().trim();
        if (s.length() == 0) {
            s = "file";
        }
        return s.length() > 120 ? s.substring(s.length() - 120) : s;
    }

    /** 目标目录里已经有同名文件时，改成「名字 (2).ext」 */
    private static File unique(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 2; i < 1000; i++) {
            File g = new File(dir, base + " (" + i + ")" + ext);
            if (!g.exists()) {
                return g;
            }
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    /**
     * 平板 → Linux：把 SAF 选中的文件拷进 /root/传入（阻塞，需在后台线程调用）。
     *
     * @return 落地后的文件；失败返回 null
     */
    public static File importUri(Context c, Uri uri, String name, Progress cb) {
        File dir = inbox(c);
        File dst = unique(dir, safeName(name));
        InputStream in = null;
        OutputStream out = null;
        try {
            in = c.getContentResolver().openInputStream(uri);
            if (in == null) {
                return null;
            }
            long total = sizeOf(c, uri);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            long last = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (cb != null && (done - last > 512 * 1024 || (total > 0 && done >= total))) {
                    last = done;
                    cb.onProgress(done, total);
                }
            }
            out.flush();
            if (cb != null) {
                cb.onProgress(done, total > 0 ? total : done);
            }
            // 图片/文档在 Linux 里是普通文件，但至少要可读、脚本要可执行
            //noinspection ResultOfMethodCallIgnored
            dst.setReadable(true, false);
            return dst;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            return null;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Linux → 平板：把容器里的文件拷到平板「下载」（阻塞，需在后台线程调用）。
     *
     * @return 落地后的文件；失败返回 null
     */
    public static File exportFile(Context c, File src, Progress cb) {
        if (src == null || !src.isFile()) {
            return null;
        }
        File dir = tabletDownload(c);
        File dst = unique(dir, safeName(src.getName()));
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            long total = src.length();
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            long last = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (cb != null && (done - last > 512 * 1024 || done >= total)) {
                    last = done;
                    cb.onProgress(done, total);
                }
            }
            out.flush();
            MediaScannerConnection.scanFile(c, new String[]{dst.getAbsolutePath()}, null, null);
            return dst;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            return null;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 最近动过的文件：传入 + 下载 / 文档 / 图片 + 桌面 + 家目录顶层，按时间倒序，最多 limit 个。
     * 隐藏文件（.Xauthority 之类）和 .desktop 启动器不算「文件」，别塞进列表里碍眼。
     */
    public static List<File> recent(Context c, int limit) {
        List<File> out = new ArrayList<>();
        File root = new File(Config.rootfsDir(c), "root");
        collect(inbox(c), out, 80, true);
        collect(new File(root, "下载"), out, 20, false);
        collect(new File(root, "Downloads"), out, 20, false);
        collect(new File(root, "文档"), out, 20, false);
        collect(new File(root, "图片"), out, 20, false);
        collect(new File(root, "Desktop"), out, 12, false);
        collect(root, out, 24, false);
        Collections.sort(out, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        List<File> r = new ArrayList<>();
        for (File f : out) {
            if (r.size() >= limit) {
                break;
            }
            r.add(f);
        }
        return r;
    }

    /** 启动脚本、日志、启动器这些是「系统零件」，不是用户文件，别混进"存出去"的候选 */
    private static boolean usable(File f, boolean allowScripts) {
        if (f == null || !f.isFile() || f.length() <= 0) {
            return false;
        }
        String n = f.getName();
        if (n.startsWith(".") || n.startsWith("linuxbox-")) {
            return false;
        }
        if (allowScripts) {
            return true;
        }
        String ln = n.toLowerCase(java.util.Locale.US);
        return !(ln.endsWith(".sh") || ln.endsWith(".py") || ln.endsWith(".desktop")
                || ln.endsWith(".pid") || ln.endsWith(".log") || ln.endsWith(".sig"));
    }

    private static void collect(File dir, List<File> out, int max, boolean allowScripts) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            return;
        }
        int n = 0;
        for (File f : fs) {
            if (n >= max) {
                break;
            }
            if (usable(f, allowScripts) && !out.contains(f)) {
                out.add(f);
                n++;
            }
        }
    }

    /** /root 下的绝对路径 → 容器内路径（列表里给人看的） */
    public static String linuxPath(Context c, File f) {
        String base = new File(Config.rootfsDir(c), "root").getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.startsWith(base)) {
            return "/root" + p.substring(base.length());
        }
        String sys = Config.rootfsDir(c).getAbsolutePath();
        if (p.startsWith(sys)) {
            return p.substring(sys.length());
        }
        return p;
    }

    public static String human(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double k = bytes / 1024.0;
        if (k < 1024) {
            return String.format(java.util.Locale.US, "%.0f KB", k);
        }
        double m = k / 1024.0;
        if (m < 1024) {
            return String.format(java.util.Locale.US, "%.1f MB", m);
        }
        return String.format(java.util.Locale.US, "%.2f GB", m / 1024.0);
    }
}
