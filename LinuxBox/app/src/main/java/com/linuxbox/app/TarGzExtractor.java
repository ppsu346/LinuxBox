package com.linuxbox.app;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 纯 Java 实现的 tar.gz 解包器，支持 ustar / GNU 长文件名 / pax 扩展头，
 * 支持普通文件、目录、符号链接、硬链接，并可恢复可执行权限。
 */
public final class TarGzExtractor {

    public interface Listener {
        void onLog(String line);

        void onProgress(int count, String currentPath);
    }

    public static class Result {
        public int files;
        public int dirs;
        public int links;
        public int skipped;
        public int failedLinks;
    }

    private TarGzExtractor() {
    }

    public static Result extract(File archive, File destDir, Listener l) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("无法创建解压目录：" + destDir);
        }
        Result res = new Result();
        byte[] header = new byte[512];
        String pendingName = null;
        String pendingLink = null;
        // 目录权限延后应用：Arch 的 tar 里有 0555 的目录，如果先 chmod 掉写位，
        // 后面往它里面写文件就会 EACCES。解包期间统一给 0755，结束时再还原。
        java.util.List<Object[]> dirModes = new java.util.ArrayList<Object[]>();

        InputStream in = new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(archive), 1 << 16), 1 << 16);

        try {
            while (true) {
                int got = readFully(in, header, 512);
                if (got == 0) {
                    break;
                }
                if (got < 512) {
                    throw new IOException("tar 头部数据不完整");
                }
                if (isZeroBlock(header)) {
                    int got2 = readFully(in, header, 512);
                    if (got2 < 512 || isZeroBlock(header)) {
                        break;
                    }
                }

                String name = cstr(header, 0, 100);
                long size = parseOctal(header, 124, 12);
                int mode = (int) parseOctal(header, 100, 8);
                int type = header[156] & 0xff;
                String linkName = cstr(header, 157, 100);
                String magic = cstr(header, 257, 6);
                String prefix = cstr(header, 345, 155);

                if (magic.startsWith("ustar") && prefix.length() > 0 && !name.startsWith("/")) {
                    name = prefix + "/" + name;
                }
                if (pendingName != null) {
                    name = pendingName;
                    pendingName = null;
                }
                if (pendingLink != null) {
                    linkName = pendingLink;
                    pendingLink = null;
                }

                // pax 扩展头
                if (type == 'x' || type == 'g') {
                    byte[] data = readData(in, size);
                    if (type == 'x') {
                        Map<String, String> kv = parsePax(data);
                        String p = kv.get("path");
                        String lp = kv.get("linkpath");
                        if (p != null && p.length() > 0) {
                            pendingName = p;
                        }
                        if (lp != null && lp.length() > 0) {
                            pendingLink = lp;
                        }
                    }
                    skipPadding(in, size);
                    continue;
                }
                // GNU 长文件名
                if (type == 'L') {
                    byte[] data = readData(in, size);
                    pendingName = cstr(data, 0, data.length);
                    skipPadding(in, size);
                    continue;
                }
                if (type == 'K') {
                    byte[] data = readData(in, size);
                    pendingLink = cstr(data, 0, data.length);
                    skipPadding(in, size);
                    continue;
                }

                String rel = normalize(name);
                if (rel.length() == 0) {
                    skipPadding(in, size);
                    continue;
                }
                if (rel.contains("..")) {
                    skipData(in, size);
                    res.skipped++;
                    continue;
                }

                File out = new File(destDir, rel);

                if (type == '5') {
                    if (!out.exists() && !out.mkdirs() && !out.isDirectory()) {
                        throw new IOException("无法创建目录：" + out);
                    }
                    chmod(out, 0755);
                    dirModes.add(new Object[]{out, Integer.valueOf(mode)});
                    res.dirs++;
                } else if (type == '2') {
                    ensureParent(out);
                    if (out.exists() || isSymlink(out)) {
                        deleteQuiet(out);
                    }
                    try {
                        Os.symlink(linkName, out.getAbsolutePath());
                        res.links++;
                    } catch (ErrnoException e) {
                        res.failedLinks++;
                        // 退化处理：符号链接建不出来时，尽量复制目标内容
                        if (!fallbackCopyLink(destDir, linkName, out)) {
                            if (res.failedLinks <= 3) {
                                l.onLog("! 符号链接失败（" + rel + "）：" + e.getMessage());
                            }
                        }
                    }
                } else if (type == '1') {
                    ensureParent(out);
                    if (out.exists()) {
                        deleteQuiet(out);
                    }
                    File srcFile = new File(destDir, normalize(linkName));
                    boolean ok = false;
                    try {
                        Os.link(srcFile.getAbsolutePath(), out.getAbsolutePath());
                        ok = true;
                        res.links++;
                    } catch (ErrnoException e) {
                        ok = copyFile(srcFile, out);
                        if (ok) {
                            chmod(out, mode);
                            res.files++;
                        }
                    }
                    if (!ok) {
                        res.skipped++;
                    }
                } else if (type == '0' || type == 0 || type == '7') {
                    ensureParent(out);
                    if (out.exists() || isSymlink(out)) {
                        deleteQuiet(out);
                    }
                    FileOutputStream fos;
                    try {
                        fos = new FileOutputStream(out);
                    } catch (java.io.FileNotFoundException e) {
                        // 父目录可能被前一次解包留成只读，放开写位再试一次
                        File parent = out.getParentFile();
                        if (parent != null) {
                            chmod(parent, 0755);
                        }
                        fos = new FileOutputStream(out);
                    }
                    BufferedOutputStream bos = new BufferedOutputStream(fos, 64 * 1024);
                    copyExactly(in, bos, size);
                    bos.flush();
                    bos.close();
                    chmod(out, mode);
                    res.files++;
                } else {
                    // 设备文件、FIFO 等在 Android 上无法创建，直接跳过
                    skipData(in, size);
                    res.skipped++;
                    continue;
                }

                // 普通文件的数据已在上面写入，其余类型（目录/链接）需要显式跳过数据区
                if (type == '0' || type == 0 || type == '7') {
                    skipPadding(in, size);
                } else {
                    skipData(in, size);
                }
                int total = res.files + res.dirs + res.links;
                if (total % 100 == 0) {
                    l.onProgress(total, rel);
                }
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        l.onProgress(res.files + res.dirs + res.links, "");
        // 还原目录权限（倒序，先子后父，避免把父目录设成只读后动不了子目录）
        for (int i = dirModes.size() - 1; i >= 0; i--) {
            File d = (File) dirModes.get(i)[0];
            int m = ((Integer) dirModes.get(i)[1]).intValue();
            chmod(d, m);
        }
        return res;
    }

    // ---------- 辅助 ----------

    private static String normalize(String name) {
        String s = name;
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static void ensureParent(File f) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists() && !p.mkdirs() && !p.isDirectory()) {
            throw new IOException("无法创建父目录：" + p);
        }
    }

    private static boolean isSymlink(File f) {
        try {
            Os.lstat(f.getAbsolutePath());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void deleteQuiet(File f) {
        if (!f.exists() && !isSymlink(f)) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getAbsolutePath(), mode & 0777);
        } catch (Exception ignored) {
        }
    }

    private static boolean fallbackCopyLink(File destDir, String linkName, File out) {
        try {
            File target = linkName.startsWith("/") ? new File(destDir, linkName) : new File(out.getParentFile(), linkName);
            File real = target.getCanonicalFile();
            if (target.isDirectory()) {
                return out.mkdirs();
            }
            if (target.isFile()) {
                return copyFile(target, out);
            }
            // 目标还不存在（前向引用），跳过即可
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean copyFile(File src, File dst) {
        try {
            if (!src.isFile()) {
                return false;
            }
            InputStream is = new FileInputStream(src);
            FileOutputStream os = new FileOutputStream(dst);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.close();
            is.close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte v : b) {
            if (v != 0) {
                return false;
            }
        }
        return true;
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(off + len, b.length);
        while (end < max && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static long parseOctal(byte[] b, int off, int len) {
        long val = 0;
        int end = off + len;
        int i = off;
        while (i < end && (b[i] == ' ' || b[i] == 0)) {
            i++;
        }
        for (; i < end; i++) {
            byte c = b[i];
            if (c < '0' || c > '7') {
                break;
            }
            val = (val << 3) + (c - '0');
        }
        return val;
    }

    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> map = new HashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int sp = pos;
            while (sp < data.length && data[sp] != ' ') {
                sp++;
            }
            if (sp >= data.length) {
                break;
            }
            String lenStr = new String(data, pos, sp - pos, java.nio.charset.StandardCharsets.US_ASCII);
            int recLen;
            try {
                recLen = Integer.parseInt(lenStr.trim());
            } catch (NumberFormatException e) {
                break;
            }
            int recEnd = pos + recLen;
            if (recLen <= 0 || recEnd > data.length) {
                break;
            }
            int kvStart = sp + 1;
            int kvEnd = recEnd - 1; // 去掉结尾换行
            int eq = -1;
            for (int i = kvStart; i < kvEnd; i++) {
                if (data[i] == '=') {
                    eq = i;
                    break;
                }
            }
            if (eq > 0) {
                String k = new String(data, kvStart, eq - kvStart, java.nio.charset.StandardCharsets.UTF_8);
                String v = new String(data, eq + 1, kvEnd - eq - 1, java.nio.charset.StandardCharsets.UTF_8);
                map.put(k, v);
            }
            pos = recEnd;
        }
        return map;
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > 16L * 1024 * 1024) {
            throw new IOException("tar 条目过大：" + size);
        }
        byte[] data = new byte[(int) size];
        int got = readFully(in, data, data.length);
        if (got < data.length) {
            throw new IOException("tar 数据不完整");
        }
        return data;
    }

    private static void copyExactly(InputStream in, java.io.OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long remain = size;
        while (remain > 0) {
            int want = (int) Math.min(buf.length, remain);
            int n = in.read(buf, 0, want);
            if (n < 0) {
                throw new IOException("tar 数据提前结束");
            }
            out.write(buf, 0, n);
            remain -= n;
        }
    }

    private static void skipData(InputStream in, long size) throws IOException {
        skipFully(in, size);
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) {
            skipFully(in, pad);
        }
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long remain = n;
        byte[] buf = new byte[8192];
        while (remain > 0) {
            int want = (int) Math.min(buf.length, remain);
            int r = in.read(buf, 0, want);
            if (r < 0) {
                throw new IOException("tar 跳过数据时提前结束");
            }
            remain -= r;
        }
    }
}
