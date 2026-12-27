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
    return max(1, int(round(v)))


DOCK_H = px(56)
ICON = px(34)
PAD_X = px(12)
PAD_Y = px(9)
RADIUS = DOCK_H / 2.0
MARGIN_B = px(10)

CSS = ("""
window#dock {
  background-color: rgba(14, 15, 22, 0.76);
  border: 1px solid rgba(255,255,255,0.13);
  border-radius: %dpx;
}
button.dockbtn {
  background: none; border: none; box-shadow: none; padding: 0;
  min-width: 0; min-height: 0; border-radius: %dpx;
}
button.dockbtn:hover { background-color: rgba(255,255,255,0.15); }
button.dockbtn:active { background-color: rgba(255,255,255,0.25); }
button.dockbtn.active { background-color: rgba(255,255,255,0.12); }
label.dockclock { color: rgba(255,255,255,0.94); }
image { -gtk-icon-style: regular; }
""" % (int(RADIUS), px(9))).encode("utf-8")

# 固定应用：提示、启动命令候选、自带图标
LAUNCHERS = [
    ("应用", ["xfce4-appfinder"], "dock-app.png"),
    ("浏览器", ["/root/browser.sh", "firefox"], "dock-web.png"),
    ("代码", ["/root/vscode.sh", "code"], "dock-code.png"),
    ("文件", ["thunar"], "dock-files.png"),
    ("终端", ["xfce4-terminal", "xterm"], "dock-term.png"),
    ("软件", ["/root/store.sh", "pamac-manager", "gnome-software", "synaptic-pkexec"], "dock-soft.png"),
    ("设置", ["xfce4-settings-manager"], "dock-set.png"),
]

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
}

IGNORE_TYPES = ("_NET_WM_WINDOW_TYPE_DESKTOP", "_NET_WM_WINDOW_TYPE_DOCK",
                "_NET_WM_WINDOW_TYPE_TOOLBAR", "_NET_WM_WINDOW_TYPE_MENU",
                "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                "_NET_WM_WINDOW_TYPE_POPUP_MENU", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                "_NET_WM_WINDOW_TYPE_NOTIFICATION")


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

        screen = self.get_screen()
        visual = screen.get_rgba_visual()
        if visual is not None:
            self.set_visual(visual)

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

        for label, cmds, png in LAUNCHERS:
            self.add_launcher(label, cmds, png)

        self.sep = Gtk.Separator(orientation=Gtk.Orientation.VERTICAL)
        self.sep.set_margin_start(px(6))
        self.sep.set_margin_end(px(6))
        self.sep.set_opacity(0.25)
        self.sep.set_no_show_all(True)
        self.box.pack_start(self.sep, False, False, 0)

        self.winbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(2))
        self.box.pack_start(self.winbox, False, False, 0)

        self.clock = Gtk.Label()
        self.clock.get_style_context().add_class("dockclock")
        self.clock.set_margin_start(px(10))
        self.clock.set_margin_end(px(2))
        self.box.pack_end(self.clock, False, False, 0)

        self._win_sig = ""
        self._tick_clock()
        GLib.timeout_add_seconds(2, self.refresh_windows)
        GLib.timeout_add(800, self.refresh_windows)
        log("start dpi=%d dock_h=%d icon=%d x11=%s" % (DPI, DOCK_H, ICON, X.ok))

    # ---------- 图标 ----------
    def _png_image(self, png):
        path = os.path.join(ICON_DIR, png)
        if not os.path.exists(path):
            return None
        try:
            pb = GdkPixbuf.Pixbuf.new_from_file(path)
            side = int(round(ICON * HIDPI))
            pb = pb.scale_simple(side, side, GdkPixbuf.InterpType.BILINEAR)
            return Gtk.Image.new_from_pixbuf(pb)
        except Exception:
            log("png fail", png, traceback.format_exc())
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
        except Exception:
            log("refresh fail", traceback.format_exc())
        return True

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
            self.move(int((scr.get_width() - w) / 2), int(scr.get_height() - h - MARGIN_B))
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
