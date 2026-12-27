#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux · macOS 风格 Dock（GTK3，零额外依赖）
- 底部居中、半透明圆角胶囊
- 左侧固定应用图标，中间显示当前打开的窗口，右侧时钟
- 窗口列表用 xprop 读取 _NET_CLIENT_LIST，点按用 X11 ClientMessage 激活，不依赖 libwnck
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
    LOG = open(os.path.join(CONF_DIR, "dock.log"), "a", buffering=1)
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
        d = 144
    return d if d >= 72 else 144


DPI = _read_dpi()
HIDPI = max(1.0, DPI / 96.0)


def px(v):
    """1.15.0：按 DPI 真实缩放（原生 2560×1600 下 HIDPI=1.33），
    这样桌面换成原生分辨率后 Dock 的物理大小和以前放大显示时一致，不会变小。"""
    return max(1, int(round(v * HIDPI)))


# 1.26.0：Dock 按触控重定尺寸。128dpi 下旧值得到 74px 高、45px 图标，
# 图标只有 6.3mm、相邻图标中心距 50px，手指点"文件/终端"容易连点两下；
# 抬到 85px 高、59px 图标、块间距 5px，命中区接近 iPad/macOS 的 Dock。
DOCK_H = px(64)
ICON = px(44)
PAD_X = px(14)
PAD_Y = px(10)
RADIUS = DOCK_H / 2.0
MARGIN_B = px(12)

CSS = ("""
window#dock {
  background-image: linear-gradient(to bottom, rgba(46,50,60,0.80), rgba(22,24,31,0.86));
  border: 1px solid rgba(255,255,255,0.16);
  border-radius: %dpx;
  box-shadow: 0 6px 18px rgba(0,0,0,0.45);
}
button.dockbtn {
  background: none; border: none; box-shadow: none; padding: 0;
  min-width: 0; min-height: 0; border-radius: %dpx;
}
button.dockbtn:hover { background-color: rgba(255,255,255,0.13); }
button.dockbtn:active { background-color: rgba(255,255,255,0.24); }
button.dockbtn.active { background-color: rgba(255,255,255,0.10); }
label.dockclock { color: rgba(255,255,255,0.96); }
image { -gtk-icon-style: regular; }
""" % (int(RADIUS), px(9))).encode("utf-8")

# 1.13.0：Dock 跟着「精简 / 完整」装法走 —— 没装的软件不放图标，点了不会没反应（死图标）
# 文件走自研 files.py（Thunar 客户端在 proot 里白屏）；终端优先 xterm（xfce4-terminal 在 proot 里静默失败）
def _has_browser():
    for p in ("/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/google-chrome-stable",
              "/usr/bin/epiphany", "/usr/bin/epiphany-browser",
              "/usr/bin/firefox", "/usr/lib/firefox/firefox"):
        if os.path.exists(p) and os.access(p, os.X_OK):
            return True
    return False


LAUNCHERS = [
    # 提示、启动命令候选、自带图标、是否可用（None=总是显示）
    ("应用", ["xfce4-appfinder"], "dock-app.png", ["/usr/bin/xfce4-appfinder"]),
    ("浏览器", ["/root/browser.sh"], "dock-web.png", "browser"),
    ("代码", ["/root/vscode.sh"], "dock-code.png", ["/opt/vscode/bin/code"]),
    ("3D 建模", ["/root/blender.sh"], "dock-blender.png", ["/usr/bin/blender"]),
    ("文件", ["/root/files.sh", "thunar"], "dock-files.png", None),
    ("终端", ["xterm", "xfce4-terminal"], "dock-term.png", None),
    ("软件", ["/root/store.sh", "synaptic"], "dock-soft.png", None),
    ("设置", ["xfce4-settings-manager"], "dock-set.png", ["/usr/bin/xfce4-settings-manager"]),
]


def _launcher_available(need):
    if need is None:
        return True
    if need == "browser":
        return _has_browser()
    for p in need:
        if os.path.exists(p) and os.access(p, os.X_OK):
            return True
    return False

# WM_CLASS → 自带图标
CLASS_ICONS = {
    "xterm": "dock-term.png",
    "Xfce4-terminal": "dock-term.png",
    "xfce4-terminal": "dock-term.png",
    "thunar": "dock-files.png",
    "Thunar": "dock-files.png",
    "xfce4-appfinder": "dock-app.png",
    "synaptic": "dock-soft.png",
    "xfce4-settings-manager": "dock-set.png",
    "mousepad": "dock-files.png",
    "ristretto": "dock-files.png",
    "firefox": "dock-web.png",
    "firefox-esr": "dock-web.png",
    "Navigator": "dock-web.png",
    "chromium": "dock-web.png",
    "code": "dock-code.png",
    "Code": "dock-code.png",
    "blender": "dock-blender.png",
    "Blender": "dock-blender.png",
    # 1.15.3：WebKitGTK 的 Epiphany 窗口类名，认成浏览器，别退化成通用窗口占位图
    "epiphany": "dock-web.png",
    "Epiphany": "dock-web.png",
    "org.gnome.Epiphany": "dock-web.png",
}

# 1.15.3：Dock 启动时只看一次"这个程序装没装"，导致在软件商城里装完浏览器还得重进桌面。
# 这里每 8 秒比一次可用性签名，变了就重建图标行（不重启 Dock 进程，不动窗口按钮）。
RESCAN_SECONDS = 8

IGNORE_TYPES = ("_NET_WM_WINDOW_TYPE_DESKTOP", "_NET_WM_WINDOW_TYPE_DOCK",
                "_NET_WM_WINDOW_TYPE_TOOLBAR", "_NET_WM_WINDOW_TYPE_MENU",
                "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                "_NET_WM_WINDOW_TYPE_POPUP_MENU", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                "_NET_WM_WINDOW_TYPE_NOTIFICATION")

# 1.15.6：这些类型的窗口不该被"新窗口铺满"动到（对话框、工具面板、通知）
IGNORE_TYPES_FIT = ("_NET_WM_WINDOW_TYPE_DIALOG", "_NET_WM_WINDOW_TYPE_UTILITY",
                    "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                    "_NET_WM_WINDOW_TYPE_MENU", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                    "_NET_WM_WINDOW_TYPE_POPUP_MENU",
                    "_NET_WM_WINDOW_TYPE_NOTIFICATION", "_NET_WM_WINDOW_TYPE_DESKTOP",
                    "_NET_WM_WINDOW_TYPE_DOCK")

# 期望尺寸小于这个值的算"小工具窗口"，保持原样（计算器量级是 300×200）
AUTOFIT_MIN_W = 560
AUTOFIT_MIN_H = 420


# ---------------- X11：激活 / 关闭窗口 ----------------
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
            self.lib.XFlush.argtypes = [ctypes.c_void_p]
            # 1.27.0：写 strut 属性。必须声明 argtypes，否则 ctypes 会把
            # Display* 当 32 位 int 传，64 位进程上直接段错误（实测）
            self.lib.XChangeProperty.restype = ctypes.c_int
            self.lib.XChangeProperty.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong,
                ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                ctypes.c_void_p, ctypes.c_int]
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
        ev.type = 33  # ClientMessage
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
        if not self.ok:
            return
        try:
            self._send(win, "_NET_CLOSE_WINDOW", 2, (1 << 20) | (1 << 19))
        except Exception:
            log("close fail", traceback.format_exc())

    def strut_bottom(self, win, bottom, width):
        """1.27.0：把 Dock 占的底部空间报给窗口管理器。

        _NET_WM_STRUT_PARTIAL 的取值顺序是
        left / right / top / bottom / left_start_y / left_end_y /
        right_start_y / right_end_y / top_start_x / top_end_x /
        bottom_start_x / bottom_end_x。
        之前只有顶栏声明了 strut，所以 _NET_WORKAREA 只让出顶部 43px，
        最大化/铺满的窗口会把底部状态栏压到 Dock 底下（文件管理器实测）。
        """
        if not self.ok:
            return
        try:
            atom = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT_PARTIAL", 0)
            vals = (ctypes.c_long * 12)(0, 0, 0, bottom, 0, 0, 0, 0, 0, 0,
                                        0, max(0, width - 1))
            self.lib.XChangeProperty(self.dpy, win, atom, 6, 32, 0,
                                     ctypes.cast(vals, ctypes.c_void_p), 12)
            atom2 = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT", 0)
            vals2 = (ctypes.c_long * 4)(0, 0, 0, bottom)
            self.lib.XChangeProperty(self.dpy, win, atom2, 6, 32, 0,
                                     ctypes.cast(vals2, ctypes.c_void_p), 4)
            self.lib.XFlush(self.dpy)
        except Exception:
            log("strut fail", traceback.format_exc())


X = X11()


# ---------------- 窗口枚举（xprop） ----------------
def run_out(args):
    try:
        p = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                           timeout=4)
        return p.stdout.decode("utf-8", "replace")
    except Exception:
        return ""


def list_windows():
    """返回 [{id, title, cls, active}]"""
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
        typ = ""
        m = re.search(r"_NET_WM_WINDOW_TYPE\(ATOM\) = (.+)", info)
        if m:
            typ = m.group(1)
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
            cls = m.group(1)
        out.append({"id": wid, "title": title or cls or "窗口", "cls": cls,
                    "active": wid == active})
    return out


class Dock(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox Dock")
        self.set_name("dock")
        self.set_decorated(False)
        self.set_resizable(False)
        self.set_type_hint(Gdk.WindowTypeHint.DOCK)
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        self.set_keep_above(True)
        self.set_accept_focus(False)
        self.set_focus_on_map(False)
        self.stick()
        # 1.15.1：DOCK 窗口没有 _NET_WM_ICON 时，libwnck 会去图标主题找默认图标；
        # 26.04 的 SVG loader 走 glycin 沙箱，在 proot 里失败会让 xfdesktop 断言退出（整屏灰）。
        # 这里给 Dock 一个真实图标兜底
        try:
            self.set_icon_from_file(os.path.join(ICON_DIR, "mb-logo.png"))
        except Exception:
            pass

        screen = self.get_screen()
        visual = screen.get_rgba_visual()
        if visual is not None:
            self.set_visual(visual)

        # 1.15.2：竖屏（逻辑宽只有 1200 左右）时 Dock 图标收一号，避免图标挤成一条
        global ICON, PAD_X, PAD_Y
        try:
            sw = screen.get_width()
            if sw and sw * 96.0 / DPI < 1500:
                ICON = px(38)
                PAD_X = px(12)
                PAD_Y = px(9)
                log("narrow screen %d -> icon=%d" % (sw, ICON))
        except Exception:
            pass

        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            screen, prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        self.box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(4))
        self.box.set_margin_start(PAD_X)
        self.box.set_margin_end(PAD_X)
        self.box.set_margin_top(PAD_Y)
        self.box.set_margin_bottom(PAD_Y)
        self.add(self.box)

        self.connect("realize", lambda *_: GLib.idle_add(self.reposition))
        self.connect("size-allocate", lambda *a: GLib.idle_add(self.reposition))
        self.connect("destroy", Gtk.main_quit)

        for label, cmds, png, need in LAUNCHERS:
            if not _launcher_available(need):
                log("skip launcher", label, "（没装，精简版不显示）")
                continue
            self.add_launcher(label, cmds, png)

        self.sep = Gtk.Separator(orientation=Gtk.Orientation.VERTICAL)
        self.sep.set_margin_start(px(6))
        self.sep.set_margin_end(px(6))
        self.sep.set_opacity(0.25)
        self.sep.set_no_show_all(True)
        self.box.pack_start(self.sep, False, False, 0)

        self.winbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(2))
        self.box.pack_start(self.winbox, False, False, 0)

        # 1.15.0：时钟交给顶部菜单栏（macOS 的时间在右上角），Dock 里不再重复放
        self.clock = Gtk.Label()
        self.clock.get_style_context().add_class("dockclock")
        self.clock.set_no_show_all(True)

        self._win_sig = ""
        self._launch_sig = self._launcher_sig()
        self._tick_clock()
        GLib.timeout_add_seconds(2, self.refresh_windows)
        GLib.timeout_add(800, self.refresh_windows)
        GLib.timeout_add_seconds(RESCAN_SECONDS, self.rescan_launchers)
        log("start dpi=%d dock_h=%d icon=%d x11=%s" % (DPI, DOCK_H, ICON, X.ok))

    # ---------- 1.15.3：装完软件自动出现图标 ----------
    @staticmethod
    def _launcher_sig():
        return tuple(label for label, _c, _p, need in LAUNCHERS if _launcher_available(need))

    def rescan_launchers(self):
        try:
            sig = self._launcher_sig()
            if sig != self._launch_sig:
                log("launchers changed", " ".join(sig))
                self.rebuild_launchers()
                self._launch_sig = sig
                self._win_sig = ""   # 让窗口按钮跟着重建一次
                self.refresh_windows()
        except Exception:
            log("rescan fail", traceback.format_exc())
        return True

    def rebuild_launchers(self):
        """清掉图标行与分隔条，按当前安装情况重排；窗口按钮行一起换新的。"""
        for child in list(self.box.get_children()):
            self.box.remove(child)
        for label, cmds, png, need in LAUNCHERS:
            if not _launcher_available(need):
                continue
            self.add_launcher(label, cmds, png)
        self.box.pack_start(self.sep, False, False, 0)
        self.box.pack_start(self.winbox, False, False, 0)
        self.box.show_all()
        self.sep.set_no_show_all(True)
        GLib.idle_add(self.reposition)

    # ---------- 图标 ----------
    @staticmethod
    def _raw_png(path):
        """纯 Python 解 PNG（RGB/RGBA 8bit）→ GdkPixbuf。
        1.14.0：Ubuntu 26.04 的 gdk-pixbuf 只用 glycin 解 PNG，而 glycin 要 bwrap 沙箱，
        proot 里起不来（Loader process exited early / bwrap --unshare-all）；
        SVG 仍走经典加载器所以桌面图标正常，Dock 的 PNG 只能自己解。"""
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
            ft = raw[p]
            p += 1
            line = bytearray(raw[p:p + stride])
            p += stride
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
                    pa = abs(b - c)
                    pb = abs(a - c)
                    pc = abs(a + b - 2 * c)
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

    def _png_image(self, png):
        path = os.path.join(ICON_DIR, png)
        if not os.path.exists(path):
            return None
        side = int(round(ICON * HIDPI))
        pb = None
        try:
            pb = GdkPixbuf.Pixbuf.new_from_file(path)
        except Exception:
            try:
                pb = self._raw_png(path)
            except Exception:
                log("png fail", png, traceback.format_exc())
        if pb is None:
            return None
        try:
            pb = pb.scale_simple(side, side, GdkPixbuf.InterpType.BILINEAR)
            return Gtk.Image.new_from_pixbuf(pb)
        except Exception:
            log("png scale fail", png, traceback.format_exc())
            return None

    def add_launcher(self, label, cmds, png):
        btn = Gtk.Button()
        btn.get_style_context().add_class("dockbtn")
        btn.set_relief(Gtk.ReliefStyle.NONE)
        btn.set_tooltip_text(label)
        img = self._png_image(png)
        if img is None:
            img = Gtk.Image.new_from_icon_name("application-x-executable", Gtk.IconSize.DIALOG)
            img.set_pixel_size(ICON)
        btn.add(img)
        btn.connect("clicked", lambda *_: self.launch(cmds))
        self.box.pack_start(btn, False, False, 0)

    @staticmethod
    def launch(cmds):
        for c in cmds:
            if os.path.isabs(c) and os.access(c, os.X_OK):
                exe = c
            else:
                exe = None
                for d in os.environ.get("PATH", "/usr/bin:/bin:/usr/sbin").split(":"):
                    p = os.path.join(d, c)
                    if os.path.exists(p) and os.access(p, os.X_OK):
                        exe = p
                        break
            if exe:
                try:
                    log("launch", exe)
                    subprocess.Popen([exe], stdout=subprocess.DEVNULL,
                                     stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                                     start_new_session=True)
                    return True
                except Exception:
                    log("launch fail", exe, traceback.format_exc())
        log("no exe among", cmds)
        return False

    # ---------- 窗口 ----------
    def refresh_windows(self):
        try:
            wins = list_windows()
            sig = "|".join("%s:%s:%s" % (w["id"], w["title"], w["active"]) for w in wins)
            if sig != self._win_sig:
                self._win_sig = sig
                self.rebuild_windows(wins)
            else:
                # 窗口标题/激活态没变，但可能 dock 尺寸变了
                pass
            self.autofit(wins)
        except Exception:
            log("refresh fail", traceback.format_exc())
        return True

    # ---------- 新窗口铺满（1.15.6） ----------
    def _autofit_enabled(self):
        try:
            with open(os.path.join(CONF_DIR, "autofit")) as f:
                return f.read().strip() != "0"
        except Exception:
            return True

    def autofit(self, wins):
        """第一次出现的大窗口直接最大化一次。

        XFCE 给新窗口的默认尺寸约 1074×818，在 2560×1600 的平板上只占左上角，
        触控用户还得自己去拉边框。这里只动「第一次出现、而且本身是应用主窗口」的窗口：
        对话框 / 工具面板 / 计算器这类小窗口不碰，用户手动还原过也不会再被顶上去。
        """
        if not self._autofit_enabled():
            return
        live = set(w["id"] for w in wins)
        if not hasattr(self, "_fit_done"):
            self._fit_done = set()
        # 窗口关掉后把记录一起清掉，同一个应用下次打开还能铺满
        self._fit_done &= live
        for w in wins:
            wid = w["id"]
            if wid in self._fit_done:
                continue
            title = w["title"]
            if title in ("桌面", "LinuxBox Dock", "LinuxBox 菜单栏"):
                self._fit_done.add(wid)
                continue
            typ = run_out(["xprop", "-id", wid, "_NET_WM_WINDOW_TYPE"])
            if any(t in typ for t in IGNORE_TYPES_FIT):
                self._fit_done.add(wid)
                continue
            state = run_out(["xprop", "-id", wid, "_NET_WM_STATE"])
            if "MAXIMIZED" in state or "FULLSCREEN" in state:
                self._fit_done.add(wid)
                continue
            # 判断是不是「固定尺寸的小工具窗口」：
            # 1) 有些程序（galculator 实测 1005×925）把最小尺寸写成屏宽的三四成，
            #    这种窗口本来就不该铺满，铺满后整个屏幕只剩一个计算器；
            # 2) 太小（占屏不到 6%）的也不动。
            hints = run_out(["xprop", "-id", wid, "WM_NORMAL_HINTS"])
            sw, sh = self.get_screen().get_width(), self.get_screen().get_height()
            mn = re.search(r"program specified minimum size: (\d+) by (\d+)", hints)
            if mn and sw and sh:
                mnw, mnh = int(mn.group(1)), int(mn.group(2))
                if mnw >= 0.30 * sw or mnh >= 0.30 * sh:
                    self._fit_done.add(wid)
                    log("autofit skip fixed", wid, mnw, mnh, title)
                    continue
            sd = re.search(r"program specified size: (\d+) by (\d+)", hints)
            if sd:
                nw, nh = int(sd.group(1)), int(sd.group(2))
                if nw < AUTOFIT_MIN_W or nh < AUTOFIT_MIN_H:
                    self._fit_done.add(wid)
                    log("autofit skip small", wid, nw, nh, title)
                    continue
            g = run_out(["xwininfo", "-id", wid])
            mw = re.search(r"Width: (\d+)", g)
            mh = re.search(r"Height: (\d+)", g)
            if mw and mh:
                ww, wh = int(mw.group(1)), int(mh.group(1))
                if ww < 8 or wh < 8:
                    # 还没映射完，下一轮再看，别急着记成“处理过”
                    continue
                if sw and sh and ww * wh < 0.06 * sw * sh:
                    self._fit_done.add(wid)
                    log("autofit skip tiny", wid, ww, wh, title)
                    continue
            run_out(["wmctrl", "-i", "-r", wid, "-b",
                     "add,maximized_vert,maximized_horz"])
            self._fit_done.add(wid)
            log("autofit", wid, title)

    def rebuild_windows(self, wins):
        for child in list(self.winbox.get_children()):
            self.winbox.remove(child)
        for w in wins:
            btn = Gtk.Button()
            btn.get_style_context().add_class("dockbtn")
            if w["active"]:
                btn.get_style_context().add_class("active")
            btn.set_relief(Gtk.ReliefStyle.NONE)
            btn.set_tooltip_text(w["title"])
            png = None
            for key, val in CLASS_ICONS.items():
                if key in w["cls"]:
                    png = val
                    break
            img = self._png_image(png or "dock-win.png")
            if img is None:
                img = Gtk.Image.new_from_icon_name("application-x-executable", Gtk.IconSize.DIALOG)
                img.set_pixel_size(ICON)
            vb = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
            vb.pack_start(img, False, False, 0)
            dot = Gtk.Label()
            dot.set_markup('<span foreground="#F88825" size="6000">\u25cf</span>')
            vb.pack_start(dot, False, False, 0)
            btn.add(vb)
            try:
                wid = int(w["id"], 16)
            except Exception:
                wid = 0
            btn.connect("clicked", lambda _b, x=wid: X.activate(x))
            btn.connect("button-press-event", self._on_btn, wid)
            self.winbox.pack_start(btn, False, False, 0)
        self.winbox.show_all()
        self.sep.set_visible(bool(wins))
        GLib.idle_add(self.reposition)
        log("wins=%d winbox_children=%d dock=%dx%d" % (
            len(wins), len(self.winbox.get_children()),
            self.get_size()[0], self.get_size()[1]))

    def _on_btn(self, btn, ev, wid):
        if ev.button == 3:
            X.close(wid)
            GLib.timeout_add(300, self.refresh_windows)
            return True
        return False

    # ---------- 定位 / 时钟 ----------
    def reposition(self):
        try:
            if self.get_window() is None:
                return False
            scr = self.get_screen()
            w, h = self.get_size()
            y = int(scr.get_height() - h - MARGIN_B)
            self.move(int((scr.get_width() - w) / 2), y)
            # 1.27.0：底部预留区跟着 Dock 实际位置走（横竖屏、图标多少都自适应）
            reserve = scr.get_height() - y
            if reserve > 0 and reserve != getattr(self, "_strut_h", None):
                self._strut_h = reserve
                X.strut_bottom(self.get_window().get_xid(), reserve, scr.get_width())
                log("strut bottom=%d dock_h=%d" % (reserve, h))
        except Exception:
            log("reposition fail", traceback.format_exc())
        return False

    def _tick_clock(self):
        self.clock.set_text(time.strftime("%H:%M"))
        GLib.timeout_add_seconds(20, self._tick_clock)
        return False


def main():
    try:
        dock = Dock()
        dock.show_all()
        dock.sep.set_visible(False)
        GLib.timeout_add(400, dock.reposition)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
