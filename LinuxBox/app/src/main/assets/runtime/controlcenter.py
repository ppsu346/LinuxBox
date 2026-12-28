#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-012 桌面控制中心：LinuxBox 自有设置面板（GTK3，由 Core.open_ui 按需启动）。

九个模块（任务书 3.5）：外观 / Dock / 桌面 / 显示 / 输入 / 系统 / Linux / 互通 / 关于。
UI 只读 lds.controlcenter.ControlCenter 的模型，写值只走 cc.set()；
不直接执行 shell、不直接改 xfconf，独立于 XFCE 设置。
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
from lds.controlcenter import ACCENT_LABELS  # noqa: E402
from lds.theme import PRESET_LABELS  # noqa: E402
from lds_ui_common import make_px, write_pid, remove_pid, show_fullscreen  # noqa: E402

CORE = get_core()
CC = getattr(CORE, "control_center", None)
CONF_DIR = os.path.expanduser("~/.config/linuxbox")
px = make_px(CONF_DIR)
PANEL_NAME = "controlcenter"

try:
    LOG = open(os.path.join(CONF_DIR, "controlcenter.log"), "a", buffering=1)
except Exception:
    LOG = sys.stderr


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, file=LOG)
    except Exception:
        pass


CSS = ("""
window#controlcenter { background-color: #0E1016; }
label.title { color: #F6F7F9; font-size: %dpx; font-weight: bold; }
label.item { color: rgba(246,247,249,0.94); font-size: %dpx; }
label.read { color: rgba(246,247,249,0.62); font-size: %dpx; }
label.hint { color: rgba(255,255,255,0.5); font-size: %dpx; }
button.nav { background: rgba(255,255,255,0.07); border: none; box-shadow: none;
  border-radius: %dpx; padding: %dpx %dpx; min-height: %dpx;
  color: rgba(246,247,249,0.92); font-size: %dpx; }
button.nav:hover { background-color: rgba(255,255,255,0.16); }
button.nav.sel { background-color: rgba(248,136,37,0.92); color: #FFFFFF; }
button.close { background: rgba(255,255,255,0.09); border: none; border-radius: %dpx;
  padding: %dpx %dpx; color: #F6F7F9; font-size: %dpx; }
switch { min-height: %dpx; }
combobox { min-height: %dpx; font-size: %dpx; color: #F6F7F9; }
scale { min-height: %dpx; }
""" % (px(24), px(16), px(15), px(13),
       px(9), px(9), px(14), px(38), px(15),
       px(9), px(8), px(16), px(14),
       px(30), px(30), px(14), px(30))).encode("utf-8")


class ControlCenterWindow(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox 控制中心")
        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            self.get_screen(), prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
        # DS-017：主题 CSS 由 ThemeManager 生成，控制中心与通知中心共用同一份视觉语言
        try:
            theme = CORE.theme_css() if CORE else b""
            if theme:
                tp = Gtk.CssProvider()
                tp.load_from_data(theme)
                Gtk.StyleContext.add_provider_for_screen(
                    self.get_screen(), tp, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
        except Exception:
            log("theme css fail", traceback.format_exc())

        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(12))
        outer.set_margin_start(px(36))
        outer.set_margin_end(px(36))
        outer.set_margin_top(px(24))
        outer.set_margin_bottom(px(16))
        self.add(outer)

        top = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(12))
        t = Gtk.Label(label="LinuxBox 控制中心")
        t.get_style_context().add_class("title")
        t.set_xalign(0)
        t.set_hexpand(True)
        top.pack_start(t, True, True, 0)
        close = Gtk.Button(label="✕  关闭")
        close.get_style_context().add_class("close")
        close.connect("clicked", lambda *_: self.close_panel())
        top.pack_end(close, False, False, 0)
        outer.pack_start(top, False, False, 0)

        body = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(18))
        body.set_vexpand(True)
        outer.pack_start(body, True, True, 0)

        self.nav = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(6))
        self.nav.set_size_request(px(210), -1)
        body.pack_start(self.nav, False, False, 0)

        sep = Gtk.Separator(orientation=Gtk.Orientation.VERTICAL)
        body.pack_start(sep, False, False, 0)

        self.right = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(10))
        self.right.set_hexpand(True)
        body.pack_start(self.right, True, True, 0)

        self.hint = Gtk.Label(label="设置即时生效并写入 ~/.config/linuxbox/；XFCE 底层设置由适配层管理")
        self.hint.get_style_context().add_class("hint")
        self.hint.set_xalign(0)
        outer.pack_start(self.hint, False, False, 0)

        self._section = "appearance"
        self._nav_btns = {}
        self._build_nav()
        self._show_section(self._section)
        self.connect("key-press-event", self._on_key)
        self.connect("destroy", self._on_destroy)
        if CORE and CORE.events:
            CORE.events.subscribe(lds_ev.CONFIG_CHANGED, self._on_config_changed)
        log("controlcenter start", "sections=", len(self._nav_btns))

    def _build_nav(self):
        secs = CC.sections() if CC else []
        for s in secs:
            b = Gtk.Button(label=s["label"])
            b.get_style_context().add_class("nav")
            b.connect("clicked", lambda _w, sid=s["id"]: self._show_section(sid))
            self.nav.pack_start(b, False, False, 0)
            self._nav_btns[s["id"]] = b
        self.nav.show_all()

    def _clear_right(self):
        for ch in list(self.right.get_children()):
            self.right.remove(ch)

    def _show_section(self, sid):
        self._section = sid
        for k, b in self._nav_btns.items():
            ctx = b.get_style_context()
            if k == sid:
                ctx.add_class("sel")
            else:
                ctx.remove_class("sel")
        self._clear_right()
        names = dict((s["id"], s["label"]) for s in (CC.sections() if CC else []))
        head = Gtk.Label(label=names.get(sid, sid))
        head.get_style_context().add_class("title")
        head.set_xalign(0)
        self.right.pack_start(head, False, False, 0)

        info = CC.info(sid) if CC else {}
        items = CC.items(sid) if CC else []
        for it in items:
            row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(12))
            row.set_margin_top(px(4))
            lab = Gtk.Label(label=it["label"])
            lab.get_style_context().add_class("item")
            lab.set_xalign(0)
            lab.set_hexpand(True)
            row.pack_start(lab, True, True, 0)
            val = info.get(it["key"], it.get("value"))
            if not it["writable"] or it["type"] == "read":
                v = Gtk.Label(label=str(val if val is not None else "—"))
                v.get_style_context().add_class("read")
                row.pack_end(v, False, False, 0)
            else:
                row.pack_end(self._widget(sid, it), False, False, 0)
            self.right.pack_start(row, False, False, 0)
        # DS-016：互通页给出真实通道的操作入口（全部走 Core，UI 不执行 shell）
        if sid == "interop":
            self.right.pack_start(self._interop_actions(), False, False, 0)
        self.right.show_all()

    def _interop_actions(self):
        box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(10))
        box.set_margin_top(px(12))
        for label, cb in (("写入剪贴板", self._on_clipboard),
                          ("发送宿主提示", self._on_host_notify),
                          ("打开通知中心", self._on_open_notifications)):
            b = Gtk.Button(label=label)
            b.get_style_context().add_class("nav")
            b.connect("clicked", cb)
            box.pack_start(b, False, False, 0)
        return box

    def _on_clipboard(self, *_):
        ok = CORE.clipboard_write("LinuxBox 剪贴板互通测试")
        self.hint.set_text("已写入剪贴板并请求宿主同步" if ok else "剪贴板通道不可用")

    def _on_host_notify(self, *_):
        ok = CORE.send_host_notification("LinuxBox ↔ Android 互通测试")
        self.hint.set_text("宿主提示已发出" if ok else "宿主通道不可用")

    def _on_open_notifications(self, *_):
        CORE.open_notification_center()

    def _widget(self, sid, it):
        typ = it["type"]
        key = it["key"]
        val = it.get("value")
        if typ == "bool":
            sw = Gtk.Switch()
            sw.set_active(bool(val))
            sw.connect("state-set", lambda _w, state, k=key: self._changed(sid, k, state))
            return sw
        if typ == "int":
            lo, hi = it.get("range", [24, 96])
            sc = Gtk.Scale.new_with_range(Gtk.Orientation.HORIZONTAL, lo, hi, 4)
            sc.set_value(float(val) if val is not None else lo)
            sc.set_size_request(px(240), -1)
            sc.connect("value-changed",
                       lambda _w, k=key: self._changed(sid, k, int(round(_w.get_value()))))
            return sc
        if typ == "choice":
            combo = Gtk.ComboBoxText()
            opts = it.get("options") or []
            for o in opts:
                if sid == "appearance" and key == "accent":
                    label = ACCENT_LABELS.get(o, o)
                elif sid == "appearance" and key == "preset":
                    label = PRESET_LABELS.get(o, o)
                else:
                    label = o
                combo.append_text(str(label))
            try:
                combo.set_active(opts.index(val))
            except Exception:
                combo.set_active(0)
            combo.connect("changed",
                          lambda _w, k=key, o=opts: self._changed(
                              sid, k, o[max(0, _w.get_active())]))
            return combo
        v = Gtk.Label(label=str(val))
        v.get_style_context().add_class("read")
        return v

    def _changed(self, sid, key, value):
        if CC is None:
            self.hint.set_text("控制中心核心模块不可用")
            return False
        r = CC.set(sid, key, value)
        self.hint.set_text(("已保存：%s = %s" % (key, value)) if r.get("ok")
                           else ("保存失败：%s" % r.get("reason")))
        return False

    def _on_config_changed(self, name=None, **kw):
        # 自己写的那次也会广播，用 idle 延迟合并，避免重复重建
        if not hasattr(self, "_refresh_queued"):
            self._refresh_queued = False
        if self._refresh_queued:
            return
        self._refresh_queued = True
        GLib.idle_add(self._do_refresh)

    def _do_refresh(self):
        self._refresh_queued = False
        try:
            self._show_section(self._section)
        except Exception:
            log("refresh fail", traceback.format_exc())
        return False

    def close_panel(self):
        self.destroy()

    def _on_destroy(self, *_):
        remove_pid(CONF_DIR, PANEL_NAME)
        log("controlcenter exit")
        Gtk.main_quit()

    def _on_key(self, _w, ev):
        if ev.keyval == Gdk.KEY_Escape:
            self.close_panel()
            return True
        return False


def main():
    try:
        write_pid(CONF_DIR, PANEL_NAME)
        win = ControlCenterWindow()
        show_fullscreen(win, PANEL_NAME)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
