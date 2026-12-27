#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-011 WindowOverview：窗口概览与工作区切换（GTK3，按需由 Core.open_overview() 启动）。

显示所有活动窗口（应用图标 / 窗口标题 / 应用名 / 工作区 / 关闭按钮），点击卡片切换，
工作区切换条调用 WorkspaceManager → _NET_CURRENT_DESKTOP ClientMessage，仍由 xfwm4 执行。
窗口状态来自 WindowTracker 的内存快照并订阅 WINDOWS_CHANGED，不自己跑 xprop。
"""
import os
import sys
import time
import traceback

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GLib  # noqa: E402

from lds.core import get_core  # noqa: E402
from lds import eventbus as lds_ev  # noqa: E402
from lds_ui_common import make_px, icon_image, write_pid, remove_pid, show_fullscreen  # noqa: E402

CORE = get_core()
CONF_DIR = os.path.expanduser("~/.config/linuxbox")
px = make_px(CONF_DIR)
PANEL_NAME = "overview"
X = CORE.x11

try:
    LOG = open(os.path.join(CONF_DIR, "overview.log"), "a", buffering=1)
except Exception:
    LOG = sys.stderr


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, file=LOG)
    except Exception:
        pass


CSS = ("""
window#overview { background-color: #0E1016; }
label.title { color: #FFFFFF; font-size: %dpx; font-weight: bold; }
label.sub { color: rgba(255,255,255,0.62); font-size: %dpx; }
label.wstitle { color: rgba(248,136,37,0.95); font-size: %dpx; }
button.nav, button.ws {
  background: rgba(255,255,255,0.08); border: none; box-shadow: none;
  border-radius: %dpx; padding: %dpx %dpx; min-height: %dpx;
  color: rgba(246,247,249,0.95); font-size: %dpx;
}
button.nav:hover, button.ws:hover { background-color: rgba(255,255,255,0.18); }
button.ws.cur { background-color: rgba(248,136,37,0.92); color: #FFFFFF; }
button.card {
  background-color: rgba(255,255,255,0.07); border: 1px solid rgba(255,255,255,0.12);
  box-shadow: none; border-radius: %dpx; padding: %dpx;
  min-width: %dpx; min-height: %dpx;
}
button.card:hover { background-color: rgba(248,136,37,0.22); }
button.card.active { border: 2px solid rgba(248,136,37,0.9); }
button.cardclose { background: none; border: none; box-shadow: none;
  border-radius: %dpx; color: rgba(255,120,110,0.95); font-size: %dpx; padding: %dpx; }
label.cardname { color: #FFFFFF; font-size: %dpx; font-weight: bold; }
label.cardinfo { color: rgba(255,255,255,0.62); font-size: %dpx; }
label.hint { color: rgba(255,255,255,0.55); font-size: %dpx; }
""" % (px(24), px(14), px(15),
       px(9), px(8), px(16), px(38), px(15),
       px(14), px(12), px(220), px(168),
       px(8), px(17), px(4),
       px(15), px(13), px(13))).encode("utf-8")

MAX_CARDS = 64


class Overview(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox 窗口概览")
        self.set_name(PANEL_NAME)
        self.set_decorated(False)
        self.set_keep_above(True)
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        screen = self.get_screen()
        # 1.35.0：不用 RGBA visual，统一由 show_fullscreen() 不透明显示（见 lds_ui_common）。
        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            screen, prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(12))
        root.set_margin_start(px(36))
        root.set_margin_end(px(36))
        root.set_margin_top(px(24))
        root.set_margin_bottom(px(16))
        self.add(root)

        top = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(12))
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(2))
        t = Gtk.Label(label="窗口概览")
        t.get_style_context().add_class("title")
        t.set_xalign(0)
        self.sub = Gtk.Label(label="")
        self.sub.get_style_context().add_class("sub")
        self.sub.set_xalign(0)
        box.pack_start(t, False, False, 0)
        box.pack_start(self.sub, False, False, 0)
        top.pack_start(box, True, True, 0)
        self.scope = Gtk.ToggleButton(label="只看当前工作区")
        self.scope.get_style_context().add_class("nav")
        self.scope.connect("toggled", lambda *_: self._rebuild())
        top.pack_end(self.scope, False, False, 0)
        close = Gtk.Button(label="✕  关闭")
        close.get_style_context().add_class("nav")
        close.connect("clicked", lambda *_: self.close_panel())
        top.pack_end(close, False, False, 0)
        root.pack_start(top, False, False, 0)

        # 工作区切换条
        wsrow = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(8))
        wslbl = Gtk.Label(label="工作区")
        wslbl.get_style_context().add_class("wstitle")
        wsrow.pack_start(wslbl, False, False, 0)
        self.wsbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(8))
        wsrow.pack_start(self.wsbox, False, False, 0)
        root.pack_start(wsrow, False, False, 0)

        self.flow = Gtk.FlowBox()
        self.flow.set_selection_mode(Gtk.SelectionMode.NONE)
        self.flow.set_homogeneous(True)
        cols = (CORE.layout_params().get("card_cols", 4)
                if CORE.layout_params() else 4)
        self.flow.set_max_children_per_line(max(2, cols))
        self.flow.set_min_children_per_line(2)
        self.flow.set_row_spacing(px(12))
        self.flow.set_column_spacing(px(12))
        scroll = Gtk.ScrolledWindow()
        scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scroll.add(self.flow)
        root.pack_start(scroll, True, True, 0)

        self.hint = Gtk.Label(label="点击卡片切换窗口 · ✕ 关闭窗口 · 工作区按钮切换 · Esc 关闭")
        self.hint.get_style_context().add_class("hint")
        self.hint.set_xalign(0)
        root.pack_start(self.hint, False, False, 0)

        self.connect("key-press-event", self._on_key)
        self.connect("destroy", self._on_destroy)
        self.connect("realize", lambda *_: GLib.idle_add(self._place))
        CORE.events.subscribe(lds_ev.WINDOWS_CHANGED, self._on_windows_changed)
        CORE.events.subscribe(lds_ev.WORKSPACE_CHANGED, self._on_windows_changed)
        self._rebuild()
        log("overview start", "windows=", len(CORE.tracker_windows()))

    def _place(self):
        try:
            w = self.get_window()
            if w is None:
                return False
            s = self.get_screen()
            w.move_resize(0, 0, s.get_width(), s.get_height())
            self.set_size_request(s.get_width(), s.get_height())
        except Exception:
            log("place fail", traceback.format_exc())
        return False

    def _on_windows_changed(self, name, **payload):
        GLib.idle_add(self._idle_rebuild)
        return None

    def _idle_rebuild(self):
        self._rebuild()
        return False

    # ---------- 工作区 ----------
    def _build_workspaces(self):
        for child in list(self.wsbox.get_children()):
            self.wsbox.remove(child)
        wm = CORE.workspaces
        st = wm.state() if wm else {}
        cur = int(st.get("current") or 0)
        names = wm.names() if wm else ["主桌面"]
        for i, name in enumerate(names):
            b = Gtk.Button(label="%d · %s" % (i + 1, name))
            b.get_style_context().add_class("ws")
            if i == cur:
                b.get_style_context().add_class("cur")
            b.connect("clicked", lambda _w, n=i: self._switch(n))
            self.wsbox.pack_start(b, False, False, 0)
        self.wsbox.show_all()

    def _switch(self, index):
        wm = CORE.workspaces
        ok = wm.switch(index) if wm else False
        log("switch workspace", index, ok)
        self._build_workspaces()
        self._rebuild()

    # ---------- 卡片 ----------
    def _windows(self):
        wins = CORE.tracker_windows()
        if self.scope.get_active():
            wm = CORE.workspaces
            cur = int((wm.state() if wm else {}).get("current") or 0)
            wins = [w for w in wins if w.get("desktop") in (-1, 0xFFFFFFFF, cur)]
        return wins[:MAX_CARDS]

    def _app_name(self, w):
        aid = w.get("app_id") or ""
        e = CORE.app_registry.get(aid) if aid else None
        if e:
            return e.name
        cls = (w.get("cls") or "").strip()
        return cls.split()[0] if cls else "应用"

    def _icon_path(self, w):
        p = w.get("icon") or ""
        if p and os.path.isfile(p):
            return p
        aid = w.get("app_id") or ""
        e = CORE.app_registry.get(aid) if aid else None
        if e:
            return CORE.app_registry.resolve_icon(e.icon)
        return None

    def _card(self, w):
        card = Gtk.Button()
        ctx = card.get_style_context()
        ctx.add_class("card")
        if w.get("active"):
            ctx.add_class("active")
        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(6))
        inner = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(8))
        inner.pack_start(icon_image(self._icon_path(w), px(46)), False, False, 0)
        vb = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(2))
        n = Gtk.Label(label=self._app_name(w))
        n.get_style_context().add_class("cardname")
        n.set_ellipsize(3)
        n.set_max_width_chars(14)
        n.set_xalign(0)
        vb.pack_start(n, False, False, 0)
        t = Gtk.Label(label=w.get("title") or "窗口")
        t.get_style_context().add_class("cardinfo")
        t.set_ellipsize(3)
        t.set_max_width_chars(16)
        t.set_xalign(0)
        vb.pack_start(t, False, False, 0)
        inner.pack_start(vb, True, True, 0)
        cb = Gtk.Button(label="✕")
        cb.get_style_context().add_class("cardclose")
        cb.connect("clicked", lambda _b, wid=w.get("id"): self._close_win(wid))
        inner.pack_end(cb, False, False, 0)
        outer.pack_start(inner, False, False, 0)
        info = Gtk.Label(label="%s%s" % (
            ("工作区 %d" % (int(w["desktop"]) + 1)) if w.get("desktop", -1) >= 0 else "所有工作区",
            " · 最小化" if w.get("minimized") else (" · 已最大化" if w.get("maximized") else "")))
        info.get_style_context().add_class("cardinfo")
        info.set_xalign(0)
        outer.pack_start(info, False, False, 0)
        card.add(outer)
        card.connect("clicked", lambda _b, wid=w.get("id"): self._activate(wid))
        return card

    def _rebuild(self):
        self._build_workspaces()
        for child in list(self.flow.get_children()):
            self.flow.remove(child)
        wins = self._windows()
        for w in wins:
            self.flow.add(self._card(w))
        self.flow.show_all()
        st = CORE.workspaces.state() if CORE.workspaces else {}
        self.sub.set_text("共 %d 个窗口 · 当前工作区 %s · %s 跟踪"
                         % (len(wins), st.get("name") or "主桌面",
                            CORE.tracker.mode if CORE.tracker else "none"))

    # ---------- 动作（EWMH ClientMessage，仍由 xfwm4 执行） ----------
    def _activate(self, wid):
        try:
            X.activate(int(wid, 16))
            log("activate", wid)
        except Exception:
            log("activate fail", wid, traceback.format_exc())
        self.close_panel()

    def _close_win(self, wid):
        try:
            X.close(int(wid, 16))
            log("close", wid)
        except Exception:
            log("close fail", wid, traceback.format_exc())
        GLib.timeout_add(300, self._idle_rebuild)

    # ---------- 关闭 ----------
    def close_panel(self):
        self.destroy()

    def _on_destroy(self, *_):
        remove_pid(CONF_DIR, PANEL_NAME)
        log("overview exit")
        Gtk.main_quit()

    def _on_key(self, _w, ev):
        if ev.keyval == Gdk.KEY_Escape:
            self.close_panel()
            return True
        return False


def main():
    try:
        write_pid(CONF_DIR, PANEL_NAME)
        win = Overview()
        show_fullscreen(win, PANEL_NAME)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
