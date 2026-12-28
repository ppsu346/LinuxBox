#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-015 通知中心：LinuxBox 自有通知面板（GTK3，由 Core.open_ui 按需启动）。

UI 只读 lds.notifications.NotificationCenter 的模型；所有写操作走 Core
（mark_read / dismiss / run_notification_action），不直接改 JSON、不执行 shell。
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
from lds_ui_common import make_px, write_pid, remove_pid, show_fullscreen  # noqa: E402

CORE = get_core()
NC = getattr(CORE, "notifications", None)
CONF_DIR = os.path.expanduser("~/.config/linuxbox")
px = make_px(CONF_DIR)
PANEL_NAME = "notifications"

try:
    LOG = open(os.path.join(CONF_DIR, "notifications.log"), "a", buffering=1)
except Exception:
    LOG = sys.stderr


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, file=LOG)
    except Exception:
        pass


CSS = ("""
window#notifications { background-color: #0E1016; }
label.ntitle { color: #F6F7F9; font-size: %dpx; font-weight: bold; }
label.nbody { color: rgba(246,247,249,0.86); font-size: %dpx; }
label.nmeta { color: rgba(246,247,249,0.55); font-size: %dpx; }
label.nhint { color: rgba(246,247,249,0.5); font-size: %dpx; }
button.nbtn { background: rgba(255,255,255,0.08); color: #F6F7F9; border: none;
  border-radius: %dpx; box-shadow: none; padding: %dpx %dpx; font-size: %dpx; }
button.nbtn:hover { background-color: rgba(255,255,255,0.18); }
button.naccent { background-color: rgba(248,136,37,0.92); color: #FFFFFF;
  border: none; border-radius: %dpx; box-shadow: none; padding: %dpx %dpx; font-size: %dpx; }
box.ncard { background-color: rgba(255,255,255,0.055); border-radius: %dpx; }
""" % (px(24), px(15), px(12), px(13),
       px(9), px(9), px(14), px(14),
       px(9), px(9), px(14), px(14), px(12))).encode("utf-8")


class NotificationWindow(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox 通知中心")
        # DS-017：先挂主题 CSS，再挂面板自己的布局样式
        try:
            theme = CORE.theme_css()
            if theme:
                tp = Gtk.CssProvider()
                tp.load_from_data(theme)
                Gtk.StyleContext.add_provider_for_screen(
                    self.get_screen(), tp, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
        except Exception:
            log("theme css fail", traceback.format_exc())
        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            self.get_screen(), prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(12))
        outer.set_margin_start(px(36))
        outer.set_margin_end(px(36))
        outer.set_margin_top(px(24))
        outer.set_margin_bottom(px(16))
        self.add(outer)

        top = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(10))
        t = Gtk.Label(label="通知中心")
        t.get_style_context().add_class("ntitle")
        t.set_xalign(0)
        t.set_hexpand(True)
        top.pack_start(t, True, True, 0)
        for label, cb in (("全部已读", self._on_read_all),
                          ("清空", self._on_clear),
                          ("测试通知", self._on_test),
                          ("✕  关闭", lambda *_: self.close_panel())):
            b = Gtk.Button(label=label)
            b.get_style_context().add_class("naccent" if label == "测试通知" else "nbtn")
            b.connect("clicked", cb)
            top.pack_end(b, False, False, 0)
        outer.pack_start(top, False, False, 0)

        self.status = Gtk.Label(label="")
        self.status.get_style_context().add_class("nhint")
        self.status.set_xalign(0)
        outer.pack_start(self.status, False, False, 0)

        self.scroll = Gtk.ScrolledWindow()
        self.scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.scroll.set_vexpand(True)
        self.list = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(10))
        self.scroll.add(self.list)
        outer.pack_start(self.scroll, True, True, 0)

        self.connect("key-press-event", self._on_key)
        self.connect("destroy", self._on_destroy)
        if CORE and CORE.events:
            CORE.events.subscribe(lds_ev.NOTIFICATIONS_CHANGED, self._on_changed)
        GLib.timeout_add_seconds(2, self._tick)
        self.refresh()

    def _tick(self):
        try:
            CORE.notification_tick()
        except Exception:
            pass
        return True

    def _on_changed(self, name=None, **kw):
        GLib.idle_add(self.refresh)
        return None

    def refresh(self):
        try:
            for ch in list(self.list.get_children()):
                self.list.remove(ch)
            items = NC.recent() if NC else []
            self.status.set_text("共 %d 条通知 · 未读 %d 条 · 最多保留 60 条，自动过期"
                                 % (len(items), NC.unread() if NC else 0))
            if not items:
                empty = Gtk.Label(label="暂无通知")
                empty.get_style_context().add_class("nhint")
                empty.set_margin_top(px(40))
                self.list.pack_start(empty, False, False, 0)
            for it in items:
                self.list.pack_start(self._card(it), False, False, 0)
            self.list.show_all()
        except Exception:
            log("refresh fail", traceback.format_exc())
        return False

    def _card(self, it):
        card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(4))
        card.get_style_context().add_class("ncard")
        card.set_margin_start(px(6))
        card.set_margin_end(px(6))
        card.set_margin_top(px(6))
        card.set_margin_bottom(px(6))
        card.set_border_width(px(14))

        head = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(10))
        title = Gtk.Label(label=("● " if not it.get("read") else "") + it["title"])
        title.get_style_context().add_class("ntitle" if not it.get("read") else "nbody")
        title.set_xalign(0)
        title.set_hexpand(True)
        title.set_line_wrap(True)
        head.pack_start(title, True, True, 0)
        lvl = it.get("level", "info")
        mark = Gtk.Label(label={"info": "信息", "warn": "提醒", "error": "错误"}.get(lvl, lvl))
        mark.get_style_context().add_class("lberror" if lvl == "error" else
                                           "lbwarn" if lvl == "warn" else "lbok")
        head.pack_end(mark, False, False, 0)
        card.pack_start(head, False, False, 0)

        if it.get("body"):
            body = Gtk.Label(label=it["body"])
            body.get_style_context().add_class("nbody")
            body.set_xalign(0)
            body.set_line_wrap(True)
            card.pack_start(body, False, False, 0)
        meta = Gtk.Label(label="%s · 来源 %s · %s" %
                         (time.strftime("%H:%M", time.localtime(it.get("ts") or 0)),
                          it.get("source", "shell"),
                          "已读" if it.get("read") else "未读"))
        meta.get_style_context().add_class("nmeta")
        meta.set_xalign(0)
        card.pack_start(meta, False, False, 0)

        row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(8))
        row.set_margin_top(px(4))
        if it.get("action"):
            b = Gtk.Button(label="执行动作：" + it["action"])
            b.get_style_context().add_class("naccent")
            b.connect("clicked", lambda _w, nid=it["id"]: self._do_action(nid))
            row.pack_start(b, False, False, 0)
        if not it.get("read"):
            b = Gtk.Button(label="标记已读")
            b.get_style_context().add_class("nbtn")
            b.connect("clicked", lambda _w, nid=it["id"]: self._do_read(nid))
            row.pack_start(b, False, False, 0)
        b = Gtk.Button(label="忽略")
        b.get_style_context().add_class("nbtn")
        b.connect("clicked", lambda _w, nid=it["id"]: self._do_dismiss(nid))
        row.pack_end(b, False, False, 0)
        card.pack_start(row, False, False, 0)
        return card

    def _do_action(self, nid):
        CORE.run_notification_action(nid)
        self.refresh()

    def _do_read(self, nid):
        if NC:
            NC.mark_read(nid)
        self.refresh()

    def _do_dismiss(self, nid):
        if NC:
            NC.dismiss(nid)
        self.refresh()

    def _on_read_all(self, *_):
        if NC:
            for it in NC.recent():
                if not it.get("read"):
                    NC.mark_read(it["id"])
        self.refresh()

    def _on_clear(self, *_):
        if NC:
            NC.dismiss_all()
        self.refresh()

    def _on_test(self, *_):
        CORE.notify("测试通知", "这是从通知中心发出的一条本地通知",
                    source="user", level="info", dedupe=False)
        self.refresh()

    def close_panel(self):
        self.destroy()

    def _on_destroy(self, *_):
        remove_pid(CONF_DIR, PANEL_NAME)
        log("notifications exit")
        Gtk.main_quit()

    def _on_key(self, _w, ev):
        if ev.keyval == Gdk.KEY_Escape:
            self.close_panel()
            return True
        return False


def main():
    try:
        write_pid(CONF_DIR, PANEL_NAME)
        win = NotificationWindow()
        show_fullscreen(win, PANEL_NAME)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
