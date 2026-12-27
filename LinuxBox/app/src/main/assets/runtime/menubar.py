#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux · macOS 风格顶部菜单栏（GTK3，零额外依赖）

结构（从左到右）：
  [logo 菜单] [当前应用名 菜单] [窗口标题] … [网络状态] [日期 时间]

1.15.0 新增：
- 顶部整条 30（按 DPI 缩放）像素菜单栏，半透明深色 + 底部细线
- 左侧 logo 菜单：关于本机 / 系统设置 / 软件商城 / 终端 / 重新启动顶栏与 Dock
- 应用菜单：当前窗口的应用名，点开可关闭 / 最小化 / 切到该窗口
- 右侧状态：网络（读 /sys/class/net 真实状态）+ 中文日期星期时钟
- 通过 _NET_WM_STRUT_PARTIAL 占住顶部空间，最大化窗口不会被顶栏压住
"""
import os
import re
import sys
import time
import ctypes
import ctypes.util
import subprocess
import traceback

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GLib, GdkPixbuf  # noqa: E402

CONF_DIR = os.path.expanduser("~/.config/linuxbox")
ICON_DIR = os.path.join(CONF_DIR, "icons")
for _d in (CONF_DIR, ICON_DIR):
    try:
        os.makedirs(_d, exist_ok=True)
    except Exception:
        pass

try:
    LOG = open(os.path.join(CONF_DIR, "menubar.log"), "a", buffering=1)
except Exception:
    LOG = sys.stderr


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, file=LOG)
    except Exception:
        pass


def _read_dpi():
    v = os.environ.get("LB_DPI", "")
    if not v:
        try:
            with open(os.path.join(CONF_DIR, "dpi")) as f:
                v = f.read().strip()
        except Exception:
            v = ""
    try:
        d = int(v)
    except Exception:
        d = 128
    return d if d >= 72 else 128


DPI = _read_dpi()
SCALE = max(1.0, DPI / 96.0)


def px(v):
    return max(1, int(round(v * SCALE)))


# 1.26.0：整条顶栏按"手指能点中"重定尺寸。128dpi 下 px(26)=35px、px(13)=17px，
# 在 2560×1600 的 12.1 寸平板上只有 4.9mm 高、字高 2.4mm，点"电池/网络"经常点到隔壁；
# 抬到 px(32)=43px / px(15)=20px，接近 macOS 在同类屏幕上的比例，仍不挡住内容。
BAR_H = px(32)
FONT = px(15)

# 1.15.1：字号在 CSS 里写死像素值。之前完全交给 Xft.dpi，一旦 dpi 被算成 500
# 整条菜单栏会被撑成 380px 高、文字竖着叠（真机截图出现过），这里不让它失控
CSS = ("""
window#menubar {
  background-color: rgba(16, 18, 24, 0.82);
  border: none;
  border-bottom: 1px solid rgba(255,255,255,0.10);
  font-size: %dpx;
}
window#menubar button {
  background: none;
  border: none;
  box-shadow: none;
  padding: 0 %dpx;
  min-width: 0;
  min-height: 0;
  border-radius: %dpx;
}
window#menubar button:hover { background-color: rgba(255,255,255,0.16); }
window#menubar button:active { background-color: rgba(255,255,255,0.26); }
label.mbtext { color: rgba(255,255,255,0.95); font-size: %dpx; }
label.mbdim  { color: rgba(255,255,255,0.66); font-size: %dpx; }
menu {
  background-color: rgba(32,34,40,0.97);
  border-radius: %dpx;
  padding: %dpx;
  font-size: %dpx;
}
menu menuitem { border-radius: %dpx; padding: %dpx %dpx; }
menu menuitem:hover { background-color: rgba(255,255,255,0.14); }
""" % (FONT, px(11), px(8), FONT, px(12), px(8), px(4), FONT, px(6), px(6), px(14)))
CSS += ("""
/* 1.31.0：顶栏下拉菜单在真机上「浅灰半透明底 + 灰字」，压在深色壁纸上几乎看不清，
   而且行高压得和 macOS 侧栏一样窄、手指容易点错行。这里把菜单固定成近实心深色、
   白字、橙色悬停、行高按 42px 给足，分隔线压到几乎看不见。 */
menu {
  background-color: rgba(24, 26, 32, 0.99);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: %dpx;
  padding: %dpx;
  font-size: %dpx;
  box-shadow: 0 %dpx %dpx rgba(0, 0, 0, 0.55);
}
menu menuitem {
  background-color: transparent;
  border-radius: %dpx;
  padding: %dpx %dpx;
  min-height: %dpx;
}
menu menuitem label { color: rgba(246, 247, 249, 0.98); font-size: %dpx; }
menu menuitem:hover, menu menuitem:active { background-color: rgba(248, 136, 37, 0.92); }
menu menuitem:hover label, menu menuitem:active label { color: #FFFFFF; }
menu separator {
  background-color: rgba(255, 255, 255, 0.10);
  min-height: 1px;
  margin: %dpx %dpx;
}
""" % (px(12), px(6), FONT, px(6), px(18), px(9), px(8), px(14), px(26), FONT, px(6), px(8)))
CSS = CSS.encode("utf-8")


# ---------------- X11 ----------------
class X11(object):
    def __init__(self):
        self.ok = False
        try:
            name = ctypes.util.find_library("X11") or "libX11.so.6"
            self.lib = ctypes.CDLL(name)
            self.lib.XOpenDisplay.restype = ctypes.c_void_p
            self.dpy = self.lib.XOpenDisplay(None)
            if not self.dpy:
                log("XOpenDisplay failed")
                return
            self.lib.XDefaultRootWindow.restype = ctypes.c_ulong
            self.lib.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
            self.root = self.lib.XDefaultRootWindow(self.dpy)
            self.lib.XInternAtom.restype = ctypes.c_ulong
            self.lib.XInternAtom.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
            self.lib.XSendEvent.restype = ctypes.c_int
            self.lib.XSendEvent.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int,
                                            ctypes.c_long, ctypes.c_void_p]
            self.lib.XRaiseWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            self.lib.XChangeProperty.restype = ctypes.c_int
            self.lib.XChangeProperty.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong,
                                                 ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                                                 ctypes.c_void_p, ctypes.c_int]
            self.lib.XFlush.argtypes = [ctypes.c_void_p]
            self.ok = True
        except Exception:
            log("X11 init fail", traceback.format_exc())

    class _ClientMsg(ctypes.Structure):
        _fields_ = [
            ("type", ctypes.c_int),
            ("serial", ctypes.c_ulong),
            ("send_event", ctypes.c_int),
            ("display", ctypes.c_void_p),
            ("window", ctypes.c_ulong),
            ("message_type", ctypes.c_ulong),
            ("format", ctypes.c_int),
            ("data", ctypes.c_long * 5),
        ]

    def _send(self, win, msg_name, data0, mask):
        atom = self.lib.XInternAtom(self.dpy, msg_name.encode(), 0)
        ev = self._ClientMsg()
        ctypes.memset(ctypes.byref(ev), 0, ctypes.sizeof(ev))
        ev.type = 33
        ev.send_event = 1
        ev.display = self.dpy
        ev.window = win
        ev.message_type = atom
        ev.format = 32
        ev.data[0] = data0
        self.lib.XSendEvent(self.dpy, self.root, 0, mask, ctypes.byref(ev))
        self.lib.XFlush(self.dpy)

    def activate(self, win):
        if not self.ok:
            return
        try:
            self._send(win, "_NET_ACTIVE_WINDOW", 2, (1 << 20) | (1 << 19))
            self.lib.XRaiseWindow(self.dpy, win)
            self.lib.XFlush(self.dpy)
        except Exception:
            log("activate fail", traceback.format_exc())

    def close(self, win):
        if self.ok:
            try:
                self._send(win, "_NET_CLOSE_WINDOW", 2, (1 << 20) | (1 << 19))
            except Exception:
                pass

    def iconify(self, win):
        if not self.ok:
            return
        try:
            self._send(win, "WM_CHANGE_STATE", 3, (1 << 20) | (1 << 19))
            self.lib.XFlush(self.dpy)
        except Exception:
            pass

    def strut(self, win, top, width):
        """给顶栏占位：_NET_WM_STRUT_PARTIAL + _NET_WM_STRUT"""
        if not self.ok:
            return
        try:
            atom = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT_PARTIAL", 0)
            vals = (ctypes.c_long * 12)(0, 0, top, 0, 0, 0, 0, 0, 0, width - 1, 0, 0)
            self.lib.XChangeProperty(self.dpy, win, atom, 6, 32, 0, ctypes.byref(vals), 12)
            atom2 = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT", 0)
            vals2 = (ctypes.c_long * 4)(0, 0, top, 0)
            self.lib.XChangeProperty(self.dpy, win, atom2, 6, 32, 0, ctypes.byref(vals2), 4)
            self.lib.XFlush(self.dpy)
        except Exception:
            log("strut fail", traceback.format_exc())


X = X11()


def run_out(args):
    try:
        p = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=4)
        return p.stdout.decode("utf-8", "replace")
    except Exception:
        return ""


IGNORE_TYPES = ("_NET_WM_WINDOW_TYPE_DESKTOP", "_NET_WM_WINDOW_TYPE_DOCK",
                "_NET_WM_WINDOW_TYPE_TOOLBAR", "_NET_WM_WINDOW_TYPE_MENU",
                "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                "_NET_WM_WINDOW_TYPE_POPUP_MENU", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                "_NET_WM_WINDOW_TYPE_NOTIFICATION")


def list_windows():
    raw = run_out(["xprop", "-root", "_NET_CLIENT_LIST"])
    ids = re.findall(r"0x[0-9a-fA-F]+", raw)
    if not ids:
        return []
    act = re.findall(r"0x[0-9a-fA-F]+", run_out(["xprop", "-root", "_NET_ACTIVE_WINDOW"]))
    active = act[0] if act else ""
    out = []
    for wid in ids:
        info = run_out(["xprop", "-id", wid, "WM_NAME", "WM_CLASS",
                        "_NET_WM_WINDOW_TYPE", "_NET_WM_STATE"])
        if not info:
            continue
        m = re.search(r"_NET_WM_WINDOW_TYPE\(ATOM\) = (.+)", info)
        typ = m.group(1) if m else ""
        if any(t in typ for t in IGNORE_TYPES):
            continue
        if "_NET_WM_STATE_SKIP_TASKBAR" in info:
            continue
        title = ""
        m = re.search(r'WM_NAME\((?:STRING|COMPOUND_TEXT|UTF8_STRING)\) = "?([^"\n]*)"?', info)
        if m:
            title = m.group(1).strip()
        cls = ""
        m = re.search(r'WM_CLASS\(STRING\) = (.+)', info)
        if m:
            cls = m.group(1).replace('"', " ").strip()
        out.append({"id": wid, "title": title or cls or "窗口", "cls": cls,
                    "active": wid == active})
    return out


# WM_CLASS 片段 → 中文应用名（顶栏显示真实应用名，不用窗口标题）
APP_NAMES = [
    # 1.15.2：自研 Python 程序（文件管理器 / 软件商城）以前直接显示 files.py、store.py，
    # 顶栏里看着像报错信息，这里补上中文名
    ("files.py", "文件管理器"), ("files", "文件管理器"),
    ("store.py", "软件商城"), ("store", "软件商城"),
    ("blender", "Blender"), ("code", "VS Code"), ("Code", "VS Code"),
    ("xterm", "终端"), ("Xfce4-terminal", "终端"), ("xfce4-terminal", "终端"),
    ("thunar", "文件"), ("Thunar", "文件"), ("mousepad", "文本编辑"),
    ("ristretto", "图像查看器"), ("synaptic", "软件商城"),
    ("xfce4-appfinder", "应用"), ("xfce4-settings-manager", "系统设置"),
    ("firefox", "浏览器"), ("chromium", "浏览器"), ("Navigator", "浏览器"),
    ("epiphany", "浏览器"), ("gimp", "GIMP"), ("inkscape", "Inkscape"),
    ("libreoffice", "LibreOffice"), ("vlc", "VLC"), ("audacity", "Audacity"),
    ("galculator", "计算器"), ("geany", "Geany"), ("evince", "文档查看器"),
    ("file-roller", "归档管理器"), ("remmina", "远程桌面"), ("onboard", "虚拟键盘"),
]


def app_name(cls, title):
    for key, name in APP_NAMES:
        if key in cls:
            return name
    if cls:
        first = cls.split()[0] if cls.split() else cls
        return first
    return title or "桌面"


def net_state():
    """读真实网络状态：有线 / 无线 / 未连接"""
    best = ""
    try:
        for n in sorted(os.listdir("/sys/class/net")):
            if n == "lo":
                continue
            try:
                with open("/sys/class/net/%s/operstate" % n) as f:
                    st = f.read().strip()
            except Exception:
                continue
            if st == "up":
                if n.startswith("wl"):
                    best = "无线"
                elif n.startswith("eth") or n.startswith("en"):
                    best = best or "有线"
                else:
                    best = best or "已连接"
        if not best:
            # 1.25.0：颜色必须写 #RRGGBB。以前这里是 rgba(...)，GTK 的 Pango 解析不了，
            # set_markup 直接报 "should be a color specification" 并被丢弃 ——
            # 顶栏那个圆点从来没显示过，网络状态其实一直只有文字。
            return "未连接", "#8C8C8C"
    except Exception:
        return "网络", "#B3B3B3"
    return best, "#50DC8C"


def battery_state():
    """1.25.0：读 App 写进来的平板状态（电量 / 充电 / 音量）。

    容器里既没有 upower 也没有可用的 sysfs 电池节点（proot 下 /sys 是安卓的），
    所以状态由 App 侧 StatusBridge 每 30 秒写一份到 ~/.cache/linuxbox/status。
    """
    p = os.path.expanduser("~/.cache/linuxbox/status")
    pct, chg, vol = None, False, None
    try:
        with open(p) as f:
            for line in f:
                k, _, v = line.strip().partition("=")
                try:
                    if k == "battery":
                        pct = int(v)
                    elif k == "charging":
                        chg = v.strip() == "1"
                    elif k == "volume":
                        vol = int(v)
                except ValueError:
                    pass
    except Exception:
        return None
    if pct is None or pct < 0:
        return None
    return pct, chg, vol


# ---------------- 顶栏 ----------------
class MenuBar(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox 菜单栏")
        self.set_name("menubar")
        self.set_decorated(False)
        # 注意：不能 set_resizable(False)。不可缩放的 GTK 窗口会强行回到「自然尺寸」，
        # resize(屏宽, 栏高) 完全不生效 —— 1.15.0 的顶栏就是这样缩成一小块的
        self.set_resizable(True)
        self.set_size_request(-1, BAR_H)
        self.set_type_hint(Gdk.WindowTypeHint.DOCK)
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        self.set_keep_above(True)
        self.set_accept_focus(False)
        self.set_focus_on_map(False)
        self.stick()
        # 1.15.1：必须给窗口一个真实图标（_NET_WM_ICON）。DOCK 类型窗口没有图标时，
        # libwnck 会去图标主题里找「默认图标」，而 26.04 的 SVG loader 走 glycin 的 bwrap 沙箱，
        # 在 proot 里必然失败 → 返回 NULL → xfdesktop 触发
        # 「Wnck: ERROR: default_icon_at_size: assertion failed」直接 Bail out，整屏变灰
        try:
            self.set_icon_from_file(os.path.join(ICON_DIR, "mb-logo.png"))
        except Exception:
            log("icon fail", traceback.format_exc())

        screen = self.get_screen()
        vis = screen.get_rgba_visual()
        if vis is not None:
            self.set_visual(vis)
        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            screen, prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        self.box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(2))
        self.box.set_margin_start(px(8))
        self.box.set_margin_end(px(10))
        self.add(self.box)

        self.cur_win = None
        self.cur_title = ""

        # 左：logo 菜单
        self.logo = Gtk.Button()
        self.logo.get_style_context().add_class("mbbtn")
        self.logo.set_relief(Gtk.ReliefStyle.NONE)
        img = self._png_image("mb-logo.png", px(18))
        if img is not None:
            self.logo.add(img)
        else:
            lbl = Gtk.Label(label="\u25c8")
            lbl.get_style_context().add_class("mbtext")
            self.logo.add(lbl)
        self.logo.connect("clicked", self._on_logo)
        self.box.pack_start(self.logo, False, False, 0)

        # 应用菜单按钮
        self.appbtn = Gtk.Button()
        self.appbtn.get_style_context().add_class("mbbtn")
        self.appbtn.set_relief(Gtk.ReliefStyle.NONE)
        self.applbl = Gtk.Label(label="桌面")
        self.applbl.get_style_context().add_class("mbtext")
        self.applbl.set_use_markup(True)
        self.applbl.set_markup('<span weight="bold">桌面</span>')
        self.appbtn.add(self.applbl)
        self.appbtn.connect("clicked", self._on_app)
        self.box.pack_start(self.appbtn, False, False, 0)

        # 中间：窗口标题
        self.titlelbl = Gtk.Label(label="")
        self.titlelbl.get_style_context().add_class("mbdim")
        self.titlelbl.set_ellipsize(3)  # Pango.EllipsizeMode.END
        # 1.15.2：竖屏时顶栏只有 1600 宽，标题不能把右边的网络/时钟挤出去
        self.titlelbl.set_width_chars(1)
        self.titlelbl.set_max_width_chars(28)
        self.titlelbl.set_use_markup(True)
        self.box.pack_start(self.titlelbl, True, True, px(6))

        # 右：电池 + 网络 + 时钟（pack_end 会把后加的放到左边，所以顺序是 电池|网络|时钟）
        self.batlbl = Gtk.Label(label="")
        self.batlbl.set_use_markup(True)
        self.batlbl.get_style_context().add_class("mbtext")
        self.batlbl.set_margin_start(px(12))
        self.batlbl.set_margin_end(px(2))
        self.netlbl = Gtk.Label(label="网络")
        self.netlbl.set_use_markup(True)
        # 1.15.2：以前这个标签没挂样式类，用主题默认灰色，在深色顶栏上显得发暗
        self.netlbl.get_style_context().add_class("mbtext")
        self.box.pack_end(self._make_clock(), False, False, 0)
        self.netlbl.set_margin_start(px(12))
        self.netlbl.set_margin_end(px(2))
        self.box.pack_end(self.netlbl, False, False, 0)
        self.box.pack_end(self.batlbl, False, False, 0)

        # 只在 realize 之后摆一次位（再挂 size-allocate 会和 set_size_request 互相触发死循环）
        self.connect("realize", lambda *_: GLib.timeout_add(200, self._place))
        self.connect("destroy", Gtk.main_quit)

        self._tick()
        GLib.timeout_add(1500, self._refresh)
        GLib.timeout_add(1000, self._tick)
        log("start scale=%.2f bar=%d" % (SCALE, BAR_H))

    def _make_clock(self):
        self.clock = Gtk.Label(label="")
        self.clock.get_style_context().add_class("mbtext")
        self.clock.set_margin_start(px(10))
        self.clock.set_margin_end(px(6))
        return self.clock

    # ---------- 图标 ----------
    @staticmethod
    def _raw_png(path):
        import struct
        import zlib
        data = open(path, "rb").read()
        if data[:8] != b"\x89PNG\r\n\x1a\n":
            return None
        pos, idat = 8, []
        w = h = ct = 0
        while pos + 8 <= len(data):
            ln, typ = struct.unpack(">I4s", data[pos:pos + 8])
            pos += 8
            chunk = data[pos:pos + ln]
            pos += ln + 4
            if typ == b"IHDR":
                w, h, bd, ct, _, _, interlace = struct.unpack(">IIBBBBB", chunk)
                if bd != 8 or interlace or ct not in (2, 6):
                    return None
            elif typ == b"IDAT":
                idat.append(chunk)
            elif typ == b"IEND":
                break
        bpp = 4 if ct == 6 else 3
        raw = zlib.decompress(b"".join(idat))
        stride = w * bpp
        out = bytearray(h * w * 4)
        prev = bytearray(stride)
        p = 0
        for y in range(h):
            ft = raw[p]; p += 1
            line = bytearray(raw[p:p + stride]); p += stride
            if ft == 1:
                for i in range(bpp, stride):
                    line[i] = (line[i] + line[i - bpp]) & 0xFF
            elif ft == 2:
                for i in range(stride):
                    line[i] = (line[i] + prev[i]) & 0xFF
            elif ft == 3:
                for i in range(stride):
                    a = line[i - bpp] if i >= bpp else 0
                    line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
            elif ft == 4:
                for i in range(stride):
                    a = line[i - bpp] if i >= bpp else 0
                    b = prev[i]
                    c = prev[i - bpp] if i >= bpp else 0
                    pa = abs(b - c); pb = abs(a - c); pc = abs(a + b - 2 * c)
                    pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                    line[i] = (line[i] + pr) & 0xFF
            prev = line
            base = y * w * 4
            if bpp == 4:
                out[base:base + w * 4] = line
            else:
                for x in range(w):
                    out[base + x * 4] = line[x * 3]
                    out[base + x * 4 + 1] = line[x * 3 + 1]
                    out[base + x * 4 + 2] = line[x * 3 + 2]
                    out[base + x * 4 + 3] = 255
        return GdkPixbuf.Pixbuf.new_from_bytes(
            GLib.Bytes.new(bytes(out)), GdkPixbuf.Colorspace.RGB, True, 8, w, h, w * 4)

    def _png_image(self, png, side):
        path = os.path.join(ICON_DIR, png)
        if not os.path.exists(path):
            return None
        try:
            pb = GdkPixbuf.Pixbuf.new_from_file(path)
        except Exception:
            try:
                pb = self._raw_png(path)
            except Exception:
                log("png fail", png, traceback.format_exc())
                return None
        if pb is None:
            return None
        try:
            pb = pb.scale_simple(side, side, GdkPixbuf.InterpType.BILINEAR)
        except Exception:
            return None
        return Gtk.Image.new_from_pixbuf(pb)

    # ---------- 菜单 ----------
    def _popup(self, menu, button):
        # 1.28.1：触屏是「按下即抬起」，在 clicked 里立刻 popup 会被同一次抬指事件
        # 当成「点在外面」而瞬间关掉（菜单只闪一下）。延后 140ms 等抬指事件走完再弹。
        menu.show_all()
        self._menu = menu  # 保住引用，避免弹窗期间被回收

        def _do():
            try:
                menu.popup_at_widget(button, Gdk.Gravity.SOUTH_WEST, Gdk.Gravity.NORTH_WEST, None)
            except Exception:
                log("popup fail", traceback.format_exc())
            return False

        GLib.timeout_add(140, _do)

    def _on_logo(self, btn):
        m = Gtk.Menu()
        info = Gtk.MenuItem(label="关于本机")
        info.connect("activate", self._about)
        m.append(info)
        m.append(Gtk.SeparatorMenuItem())
        # 1.30.0：把「平板输入法 / 触控手势 / 浮钮开关」搬到顶栏来。
        # 之前这三个入口是 App 层两颗浮钮，永远压在最上面的角落里；
        # 现在改成往容器里放一个请求文件（/root/.config/linuxbox/req/<key>），
        # App 侧轮询到就执行，浮钮可以彻底收起来，不再挡任何窗口内容。
        for text, key in (("软键盘（平板输入法）", "kbd"),
                          ("触控手势面板", "gesture"),
                          ("显示 / 隐藏浮钮", "fab")):
            it = Gtk.MenuItem(label=text)
            it.connect("activate", lambda _w, k=key: self._req(k))
            m.append(it)
        m.append(Gtk.SeparatorMenuItem())
        for text, cmd in (("系统设置", ["xfce4-settings-manager"]),
                          ("软件商城", ["/root/store.sh", "synaptic"]),
                          ("终端", ["xterm"]),
                          ("文件", ["/root/files.sh", "thunar"])):
            it = Gtk.MenuItem(label=text)
            it.connect("activate", lambda _w, c=cmd: self._launch(c))
            m.append(it)
        m.append(Gtk.SeparatorMenuItem())
        restart = Gtk.MenuItem(label="重新启动顶栏与 Dock")
        restart.connect("activate", lambda *_: self._launch(["/root/startdock.sh"]))
        m.append(restart)
        self._popup(m, btn)

    def _req(self, key):
        """给 App 侧留一个请求文件，App 轮询到就执行（弹键盘 / 拉手势面板 / 切浮钮）"""
        try:
            d = "/root/.config/linuxbox/req"
            os.makedirs(d, exist_ok=True)
            open(os.path.join(d, key), "w").close()
            log("req", key)
        except Exception:
            log("req fail", key, traceback.format_exc())

    def _on_app(self, btn):
        m = Gtk.Menu()
        wins = [w for w in list_windows() if w["title"] != "桌面"]
        if self.cur_win:
            wid = int(self.cur_win["id"], 16)
            a = Gtk.MenuItem(label="切到「%s」" % app_name(self.cur_win["cls"], self.cur_win["title"]))
            a.connect("activate", lambda *_: X.activate(wid))
            m.append(a)
            mn = Gtk.MenuItem(label="最小化")
            mn.connect("activate", lambda *_: X.iconify(wid))
            m.append(mn)
            m.append(Gtk.SeparatorMenuItem())
            c = Gtk.MenuItem(label="关闭窗口")
            c.connect("activate", lambda *_: X.close(wid))
            m.append(c)
        else:
        # 没有窗口时给一个可用入口（避免空菜单）
            it = Gtk.MenuItem(label="打开应用")
            it.connect("activate", lambda *_: self._launch(["xfce4-appfinder"]))
            m.append(it)
        # 1.28.0：多窗口排布。平板上一开窗就铺满，两个窗口没法同时看；
        # 这里给「并排 / 铺满 / 叠放」三个动作，排布范围用 _NET_WORKAREA（已让开顶栏和 Dock）
        if len(wins) >= 2:
            wx, wy, ww, wh = self._workarea()
            pair = Gtk.MenuItem(label="左右并排" if ww >= wh else "上下分屏")
            pair.connect("activate", lambda *_: self._arrange("pair"))
            m.append(Gtk.SeparatorMenuItem())
            m.append(pair)
            cas = Gtk.MenuItem(label="叠放居中（%d 个窗口）" % len(wins))
            cas.connect("activate", lambda *_: self._arrange("cascade"))
            m.append(cas)
        if wins:
            mx = Gtk.MenuItem(label="全部铺满")
            mx.connect("activate", lambda *_: self._arrange("max"))
            if len(wins) < 2:
                m.append(Gtk.SeparatorMenuItem())
            m.append(mx)
        self._popup(m, btn)

    def _workarea(self):
        """_NET_WORKAREA 已经把顶栏(43)和 Dock(121)都让出来了，直接用它"""
        try:
            out = run_out(["xprop", "-root", "_NET_WORKAREA"])
            mt = re.search(r"=\s*(\d+),\s*(\d+),\s*(\d+),\s*(\d+)", out)
            if mt:
                x, y, w, h = (int(g) for g in mt.groups())
                if w > 32 and h > 32:
                    return x, y, w, h
        except Exception:
            log("workarea fail", traceback.format_exc())
        scr = self.get_screen()
        return 0, BAR_H, scr.get_width(), max(64, scr.get_height() - BAR_H)

    def _arrange(self, mode):
        wins = [w for w in list_windows() if w["title"] != "桌面"]
        if not wins:
            return
        x, y, w, h = self._workarea()
        # 先把最大化状态摘掉，否则 wmctrl -e 的尺寸不生效
        for win in wins:
            run_out(["wmctrl", "-i", "-r", win["id"], "-b",
                     "remove,maximized_vert,maximized_horz"])
        if mode == "pair" and len(wins) >= 2:
            a, b = wins[-2], wins[-1]
            gap = px(6)
            if w >= h:
                aw = (w - gap) // 2
                self._place_win(a, x, y, aw, h)
                self._place_win(b, x + aw + gap, y, w - aw - gap, h)
            else:
                ah = (h - gap) // 2
                self._place_win(a, x, y, w, ah)
                self._place_win(b, x, y + ah + gap, w, h - ah - gap)
            X.activate(int(b["id"], 16))
            log("arrange pair %s / %s" % (a["title"], b["title"]))
        elif mode == "cascade":
            n = len(wins)
            cw, ch = int(w * 0.72), int(h * 0.8)
            step = px(36)
            for i, win in enumerate(wins):
                self._place_win(win, x + step * i, y + step * i, cw, ch)
            X.activate(int(wins[-1]["id"], 16))
            log("arrange cascade %d" % n)
        else:
            for win in wins:
                run_out(["wmctrl", "-i", "-r", win["id"], "-b",
                         "add,maximized_vert,maximized_horz"])
            log("arrange max %d" % len(wins))

    @staticmethod
    def _place_win(win, x, y, w, h):
        run_out(["wmctrl", "-i", "-r", win["id"], "-e",
                 "0,%d,%d,%d,%d" % (int(x), int(y), int(w), int(h))])

    def _about(self, *_):
        wins = list_windows()
        try:
            geo = os.environ.get("LB_GEOM", "")
        except Exception:
            geo = ""
        d = Gtk.Dialog(title="关于本机")
        d.set_default_size(px(360), -1)
        d.add_button("好", Gtk.ResponseType.OK)
        lbl = Gtk.Label()
        lbl.set_line_wrap(True)
        lbl.set_xalign(0)
        lbl.set_markup(
            "<b>掌上Linux 1.15.1</b>\n"
            "%s\n\n"
            "分辨率 %s · %d dpi\n"
            "窗口 %d 个 · 顶栏为自研 macOS 风格菜单栏\n"
            % (os.environ.get("LB_SYSTEM", "Linux"), geo or "-", DPI, len(wins)))
        box = d.get_content_area()
        box.set_margin_top(px(10))
        box.set_margin_start(px(12))
        box.set_margin_end(px(12))
        box.add(lbl)
        d.show_all()
        d.run()
        d.destroy()

    @staticmethod
    def _launch(cmds):
        for c in cmds:
            exe = None
            if os.path.isabs(c) and os.access(c, os.X_OK):
                exe = c
            else:
                for d in os.environ.get("PATH", "/usr/bin:/bin").split(":"):
                    p = os.path.join(d, c)
                    if os.path.exists(p) and os.access(p, os.X_OK):
                        exe = p
                        break
            if exe:
                try:
                    subprocess.Popen([exe], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                     stdin=subprocess.DEVNULL, start_new_session=True)
                    return True
                except Exception:
                    log("launch fail", exe, traceback.format_exc())
        return False

    # ---------- 刷新 ----------
    def _refresh(self):
        try:
            wins = list_windows()
            act = None
            for w in wins:
                if w["active"]:
                    act = w
                    break
            if act is None and wins:
                act = wins[0]
            self.cur_win = act
            name = app_name(act["cls"], act["title"]) if act else "桌面"
            self.applbl.set_markup('<span weight="bold">%s</span>' % GLib.markup_escape_text(name))
            title = act["title"] if act else ""
            if title and title != name:
                self.titlelbl.set_text(title)
            else:
                self.titlelbl.set_text("")
            st, color = net_state()
            self.netlbl.set_markup('<span foreground="%s">●</span> %s'
                                   % (color, GLib.markup_escape_text(st)))
            bs = battery_state()
            if bs is None:
                self.batlbl.set_text("")
            else:
                pct, chg, vol = bs
                if chg:
                    self.batlbl.set_markup('<span foreground="#50DC8C">电池 %d%% 充电中</span>' % pct)
                else:
                    c = "#FF786E" if pct <= 20 else "#D9D9D9"
                    self.batlbl.set_markup('<span foreground="%s">电池 %d%%</span>' % (c, pct))
        except Exception:
            log("refresh fail", traceback.format_exc())
        return True

    def _tick(self):
        try:
            wd = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"][time.localtime().tm_wday]
            self.clock.set_text("%d月%d日 %s  %s"
                                % (time.localtime().tm_mon, time.localtime().tm_mday, wd,
                                   time.strftime("%H:%M")))
        except Exception:
            log("tick fail", traceback.format_exc())
        return True

    def _place(self):
        try:
            win = self.get_window()
            if win is None:
                return False
            scr = self.get_screen()
            w = scr.get_width()
            # 直接走 Gdk 的 move_resize：不受 WM 的几何协商影响，位置和高度都能钉死
            win.move_resize(0, 0, w, BAR_H)
            self.set_size_request(w, BAR_H)
            X.strut(win.get_xid(), BAR_H, w)
            if not getattr(self, "_placed_logged", False):
                self._placed_logged = True
                log("place %dx%d at 0,0" % (w, BAR_H))
        except Exception:
            log("place fail", traceback.format_exc())
        return False


def main():
    try:
        bar = MenuBar()
        bar.show_all()
        GLib.timeout_add(300, bar._place)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
