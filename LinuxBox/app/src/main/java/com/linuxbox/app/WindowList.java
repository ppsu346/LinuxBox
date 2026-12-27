package com.linuxbox.app;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/**
 * 1.19.0：窗口切换器。
 *
 * 平板上的难点不是「怎么同时开两个窗口」，而是「开完怎么切」——
 * 窗口铺满全屏、桌面和 Dock 都被压在下面，只能靠 Alt+Tab 摸黑切。
 * 这里从 X 里把窗口表拿出来（wmctrl），App 用一只手点就能切过去或关掉。
 */
public final class WindowList {

    public static class Win {
        public String id = "";
        public String title = "";
        public int w;
        public int h;
        public boolean active;

        public String sizeLabel() {
            return w + " × " + h;
        }
    }

    private WindowList() {
    }

    private static String run(Context c, String cmd) {
        try {
            return ProotShell.runForOutput(c, cmd, 8000);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 列出可切换的窗口。桌面本身、我们的菜单栏和 Dock 不算窗口（它们常驻在那儿）。
     */
    public static List<Win> list(Context c) {
        List<Win> out = new ArrayList<>();
        // 一次拿全：窗口表 + 当前活动窗口，省得为同一个面板起两次容器
        String raw = run(c, "export DISPLAY=:1; wmctrl -lG 2>/dev/null; echo __SEP__; "
                + "xprop -root _NET_ACTIVE_WINDOW 2>/dev/null");
        String active = "";
        int sep = raw.indexOf("__SEP__");
        String table = sep >= 0 ? raw.substring(0, sep) : raw;
        if (sep >= 0) {
            String tail = raw.substring(sep + 7);
            int hash = tail.indexOf("0x");
            if (hash >= 0) {
                int end = hash;
                while (end < tail.length() && "0123456789abcdefABCDEFx".indexOf(tail.charAt(end)) >= 0) {
                    end++;
                }
                active = tail.substring(hash, end).toLowerCase();
            }
        }

        String[] lines = table.split("\n");
        for (String line : lines) {
            String s = line.trim();
            if (s.length() == 0) {
                continue;
            }
            // 0x01200007 -1 0    0    2560 1600 localhost 桌面
            String[] f = s.split("\\s+", 8);
            if (f.length < 8 || !f[0].startsWith("0x")) {
                continue;
            }
            Win w = new Win();
            w.id = f[0];
            try {
                // 字段顺序：id 桌面 x y 宽 高 主机 标题
                w.w = Integer.parseInt(f[4]);
                w.h = Integer.parseInt(f[5]);
            } catch (Exception ignored) {
            }
            w.title = f[7].trim();
            String t = w.title;
            if (t.equals("桌面") || t.startsWith("LinuxBox 菜单栏") || t.startsWith("LinuxBox Dock")
                    || t.length() == 0) {
                continue;
            }
            w.active = norm(w.id).equals(norm(active));
            out.add(w);
        }
        // 当前窗口排最前，其余按标题稳定排序，避免每次打开顺序乱跳
        java.util.Collections.sort(out, new java.util.Comparator<Win>() {
            @Override
            public int compare(Win a, Win b) {
                if (a.active != b.active) {
                    return a.active ? -1 : 1;
                }
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        return out;
    }

    /** wmctrl 打 0x01400003，xprop 打 0x1400003，去掉前导 0 再比 */
    private static String norm(String id) {
        String s = id == null ? "" : id.trim().toLowerCase();
        if (!s.startsWith("0x")) {
            return s;
        }
        String hex = s.substring(2).replaceFirst("^0+", "");
        return "0x" + (hex.length() == 0 ? "0" : hex);
    }

    /** 切到某个窗口（自己会把它提到最前） */
    public static boolean activate(Context c, String id) {
        if (id == null || id.length() == 0) {
            return false;
        }
        String r = run(c, "export DISPLAY=:1; wmctrl -i -a " + id + " 2>&1; echo RC=$?");
        return r.contains("RC=0");
    }

    /** 关掉某个窗口（等同点它标题栏上的关闭，程序自己会问要不要保存） */
    public static boolean close(Context c, String id) {
        if (id == null || id.length() == 0) {
            return false;
        }
        String r = run(c, "export DISPLAY=:1; wmctrl -i -c " + id + " 2>&1; echo RC=$?");
        return r.contains("RC=0");
    }
}
