#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-010 Launchpad：全屏应用启动器（GTK3，按需由 Core.open_launchpad() 启动）。

功能（任务书 3.3 / DS-010）：全部应用、搜索、分类、最近使用、收藏、
固定/取消固定到 Dock（等价于"拖动应用到 Dock"的落地入口）、点击启动。
第一版只用 AppRegistry 的本地应用索引，不引入全文索引系统；不执行 shell。
"""
import os
import sys
import time
import traceback

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GLib  # noqa: E402

from lds.core import get_core, UI_SCRIPTS  # noqa: E402
from lds import eventbus as lds_ev  # noqa: E402
from lds.appregistry import category_of  # noqa: E402
from lds_ui_common import make_px, icon_image, write_pid, remove_pid, show_fullscreen  # noqa: E402

CORE = get_core()
CONF_DIR = os.path.expanduser("~/.config/linuxbox")
px = make_px(CONF_DIR)
PANEL_NAME = "launchpad"

try:
    LOG = open(os.path.join(CONF_DIR, "launchpad.log"), "a", buffering=1)
except Exception:
    LOG = sys.stderr


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, file=LOG)
    except Exception:
        pass


CSS = ("""
window#launchpad { background-color: #0E1016; }
entry.search {
  background-color: rgba(255,255,255,0.10); color: #FFFFFF;
  border: 1px solid rgba(255,255,255,0.18); border-radius: %dpx;
  padding: %dpx %dpx; font-size: %dpx; min-height: %dpx;
}
entry.search:focus { border-color: rgba(248,136,37,0.85); }
button.nav, button.cat {
  background: rgba(255,255,255,0.08); border: none; box-shadow: none;
  border-radius: %dpx; padding: %dpx %dpx; min-height: %dpx;
  color: rgba(246,247,249,0.95); font-size: %dpx;
}
button.nav:hover, button.cat:hover { background-color: rgba(255,255,255,0.18); }
button.cat.sel { background-color: rgba(248,136,37,0.92); color: #FFFFFF; }
button.appbtn {
  background: none; border: none; box-shadow: none; border-radius: %dpx;
  padding: %dpx; min-width: %dpx; min-height: %dpx;
}
button.appbtn:hover { background-color: rgba(255,255,255,0.12); }
label.appname { color: rgba(246,247,249,0.96); font-size: %dpx; }
label.hint { color: rgba(255,255,255,0.55); font-size: %dpx; }
menu {
  background-color: rgba(24,26,32,0.99); border: 1px solid rgba(255,255,255,0.14);
  border-radius: %dpx; padding: %dpx; font-size: %dpx;
}
menu menuitem { border-radius: %dpx; padding: %dpx %dpx; min-height: %dpx; }
menu menuitem label { color: rgba(246,247,249,0.98); font-size: %dpx; }
menu menuitem:hover, menu menuitem:active { background-color: rgba(248,136,37,0.92); }
""" % (px(12), px(10), px(14), px(19), px(38),
       px(9), px(8), px(16), px(38), px(15),
       px(12), px(8), px(96), px(96), px(14), px(13),
       px(12), px(6), px(15), px(9), px(8), px(14), px(26), px(15))).encode("utf-8")

MAX_ITEMS = 120       # 一次最多渲染的应用数，避免异常索引撑爆 UI


class Launchpad(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL)
        self.set_title("LinuxBox 应用启动器")
        self.set_name(PANEL_NAME)
        self.set_decorated(False)
        self.set_keep_above(True)
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        self.set_accept_focus(True)
        screen = self.get_screen()
        # 1.35.0：不再 set_visual(rgba_visual) —— Xvnc 24bit + xcompmgr 下
        # ARGB 半透明窗口可能不进 VNC 帧缓冲（进程活着但窗口看不见）。
        # 统一由 lds_ui_common.show_fullscreen() 用不透明背景 + fullscreen() 显示。
        prov = Gtk.CssProvider()
        prov.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_screen(
            screen, prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(10))
        root.set_margin_start(px(36))
        root.set_margin_end(px(36))
        root.set_margin_top(px(24))
        root.set_margin_bottom(px(16))
        self.add(root)

        # 顶部：搜索 + 关闭
        top = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(12))
        self.entry = Gtk.Entry()
        self.entry.set_name("search")
        self.entry.get_style_context().add_class("search")
        self.entry.set_placeholder_text("搜索应用（名称 / 描述 / 命令 / 分类）")
        self.entry.set_hexpand(True)
        self.entry.connect("changed", lambda *_: self._rebuild())
        top.pack_start(self.entry, True, True, 0)
        close = Gtk.Button(label="✕  关闭")
        close.get_style_context().add_class("nav")
        close.connect("clicked", lambda *_: self.close_panel())
        top.pack_end(close, False, False, 0)
        root.pack_start(top, False, False, 0)

        # 分类行
        self.catbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(8))
        root.pack_start(self.catbox, False, False, 0)
        self._category = "全部"
        self._cat_btns = {}
        self._build_categories()

        # 应用网格
        self.flow = Gtk.FlowBox()
        self.flow.set_selection_mode(Gtk.SelectionMode.NONE)
        self.flow.set_homogeneous(True)
        cols = (CORE.layout_params().get("grid_cols", 6)
                if CORE.layout_params() else 6)
        self.flow.set_max_children_per_line(max(2, cols))
        self.flow.set_min_children_per_line(max(2, cols - 2))
        self.flow.set_row_spacing(px(10))
        self.flow.set_column_spacing(px(10))
        scroll = Gtk.ScrolledWindow()
        scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scroll.add(self.flow)
        root.pack_start(scroll, True, True, 0)

        self.hint = Gtk.Label(label="点击启动 · 长按或右键可固定到 Dock / 收藏 · Esc 关闭")
        self.hint.get_style_context().add_class("hint")
        self.hint.set_xalign(0)
        root.pack_start(self.hint, False, False, 0)

        self.connect("key-press-event", self._on_key)
        self.connect("destroy", self._on_destroy)
        self._rebuild()
        log("launchpad start", "apps=", len(CORE.app_registry.apps()))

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

    # ---------- 分类 ----------
    def _categories(self):
        cats = ["全部", "最近使用", "收藏"]
        for e in CORE.app_registry.apps():
            c = category_of(e)
            if c not in cats:
                cats.append(c)
        return cats

    def _build_categories(self):
        for cat in self._categories():
            b = Gtk.Button(label=cat)
            b.get_style_context().add_class("cat")
            b.connect("clicked", lambda _w, c=cat: self._select_category(c))
            self.catbox.pack_start(b, False, False, 0)
            self._cat_btns[cat] = b
        self._sync_cat_styles()

    def _sync_cat_styles(self):
        for cat, b in self._cat_btns.items():
            ctx = b.get_style_context()
            if cat == self._category:
                ctx.add_class("sel")
            else:
                ctx.remove_class("sel")

    def _select_category(self, cat):
        self._category = cat
        self._sync_cat_styles()
        self._rebuild()

    # ---------- 数据 ----------
    def _by_ids(self, ids):
        reg = CORE.app_registry
        out = []
        for a in ids or []:
            e = reg.get(a)
            if e is not None and e not in out:
                out.append(e)
        return out

    def _entries(self):
        reg = CORE.app_registry
        cfg = CORE.config
        if self._category == "最近使用":
            apps = self._by_ids(cfg.get("launcher", "recent", []) if cfg else [])
        elif self._category == "收藏":
            apps = self._by_ids(cfg.get("launcher", "favorites", []) if cfg else [])
        elif self._category == "全部":
            apps = reg.apps()
        else:
            apps = reg.by_category(self._category)
        q = self.entry.get_text().strip() if self.entry else ""
        if q:
            fields = (cfg.get("launcher", "search_fields", None) if cfg else None) \
                or ["name", "comment", "exec", "categories", "app_id"]
            hits = set(e.app_id for e in reg.search(q, fields=fields))
            apps = [e for e in apps if e.app_id in hits]
        return apps[:MAX_ITEMS]

    def _rebuild(self):
        for child in list(self.flow.get_children()):
            self.flow.remove(child)
        apps = self._entries()
        for e in apps:
            btn = Gtk.Button()
            btn.get_style_context().add_class("appbtn")
            btn.set_tooltip_text(e.name)
            vb = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=px(6))
            icon = CORE.app_registry.resolve_icon(e.icon)
            vb.pack_start(icon_image(icon, px(64)), False, False, 0)
            lbl = Gtk.Label(label=e.name)
            lbl.get_style_context().add_class("appname")
            lbl.set_ellipsize(3)  # Pango.EllipsizeMode.END
            lbl.set_max_width_chars(12)
            vb.pack_start(lbl, False, False, 0)
            btn.add(vb)
            btn.connect("clicked", lambda _b, a=e.app_id: self._launch(a))
            btn.connect("button-press-event", self._on_btn, e.app_id)
            try:
                g = Gtk.GestureLongPress.new(btn)
                g.connect("pressed", lambda _g, _x, _y, a=e.app_id, b=btn:
                          self._app_menu(a, b))
                btn._longpress = g      # 持有引用，避免手势被 GC
            except Exception:
                pass
            self.flow.add(btn)
        self.flow.show_all()

    # ---------- 菜单（固定 / 收藏） ----------
    def _on_btn(self, btn, event, app_id):
        if event.button == 3:
            self._app_menu(app_id, btn)
            return True
        return False

    def _popup(self, menu, button):
        menu.show_all()
        self._menu = menu

        def _do():
            try:
                menu.popup_at_widget(button, Gdk.Gravity.SOUTH_WEST,
                                     Gdk.Gravity.NORTH_WEST, None)
            except Exception:
                log("popup fail", traceback.format_exc())
            return False

        GLib.timeout_add(140, _do)

    def _pinned(self):
        cfg = CORE.config
        p = list(cfg.get("dock", "pinned", []) or []) if cfg else []
        return p if p else CORE.app_registry.default_pinned()

    def _set_pinned(self, ids, publish=True):
        cfg = CORE.config
        if not cfg:
            return False
        cb = (lambda **kw: CORE.events.publish(lds_ev.CONFIG_CHANGED, **kw)) if publish else None
        return cfg.set("dock", "pinned", ids, publish=cb)

    def _favorites(self):
        return list(CORE.config.get("launcher", "favorites", []) or []) if CORE.config else []

    def _set_favorites(self, ids):
        return CORE.config.set("launcher", "favorites", ids)

    def _app_menu(self, app_id, button):
        e = CORE.app_registry.get(app_id)
        name = e.name if e else app_id
        m = Gtk.Menu()
        it = Gtk.MenuItem(label="打开 %s" % name)
        it.connect("activate", lambda *_: self._launch(app_id))
        m.append(it)
        m.append(Gtk.SeparatorMenuItem())
        pinned = app_id in self._pinned()
        it = Gtk.MenuItem(label="从 Dock 取消固定" if pinned else "固定到 Dock")
        it.connect("activate", lambda *_: self._toggle_pin(app_id))
        m.append(it)
        fav = app_id in self._favorites()
        it = Gtk.MenuItem(label="取消收藏" if fav else "加入收藏")
        it.connect("activate", lambda *_: self._toggle_fav(app_id))
        m.append(it)
        self._popup(m, button)

    def _toggle_pin(self, app_id):
        ids = self._pinned()
        if app_id in ids:
            ids = [a for a in ids if a != app_id]
        else:
            ids.append(app_id)
        ok = self._set_pinned(ids)
        self.hint.set_text(("已固定到 Dock：%s" % app_id) if ok else "固定失败")
        log("toggle pin", app_id, "pinned=", app_id in ids, "ok=", ok)
        self._rebuild()

    def _toggle_fav(self, app_id):
        ids = self._favorites()
        if app_id in ids:
            ids = [a for a in ids if a != app_id]
        else:
            ids.insert(0, app_id)
        self._set_favorites(ids[:50])
        self._rebuild()

    # ---------- 启动 / 关闭 ----------
    def _launch(self, app_id):
        r = CORE.launch(app_id)
        if r is None or not r.ok:
            self.hint.set_text("未能启动：%s" % app_id)
            log("launch fail", app_id, r.reason if r else "no-core")
            return
        log("launch", app_id, "pid=", r.pid)
        self.close_panel()

    def close_panel(self):
        self.destroy()

    def _on_destroy(self, *_):
        remove_pid(CONF_DIR, PANEL_NAME)
        log("launchpad exit")
        Gtk.main_quit()

    def _on_key(self, _w, ev):
        if ev.keyval == Gdk.KEY_Escape:
            self.close_panel()
            return True
        return False


def main():
    try:
        write_pid(CONF_DIR, PANEL_NAME)
        win = Launchpad()
        show_fullscreen(win, PANEL_NAME)
        Gtk.main()
    except Exception:
        log("FATAL", traceback.format_exc())
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
