#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux · 软件商城（GTK3，零额外依赖，Chinese UI）

后端直接调用系统包管理器命令行，不依赖 PackageKit / dbus / polkit（proot 里起不来）：
  - CachyOS（Arch Linux ARM）：pacman -Sy / -S / -Rns / -Ss
  - Ubuntu / Linux Mint：       apt-get update / install / remove + apt-cache search

功能：
  · 分类浏览内置精选软件（开发 / 办公 / 影音 / 网络 / 图形 / 系统）
  · 顶部搜索框同时搜「精选目录」和「系统软件源」，源里搜到的包也能一键安装
  · 一键安装 / 卸载 / 打开，安装日志实时滚动，装完自动刷新桌面图标
"""
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time

try:
    import gi
    gi.require_version("Gtk", "3.0")
    gi.require_version("Gdk", "3.0")
    from gi.repository import Gtk, Gdk, GLib, Pango
except Exception as exc:  # pragma: no cover
    sys.stderr.write("需要 python3-gi / GTK3：%s\n" % exc)
    sys.exit(2)

HOME = os.path.expanduser("~")
CONF_DIR = os.path.join(HOME, ".config", "linuxbox")
CATALOG_PATH = os.path.join(CONF_DIR, "store-catalog.json")
LOG_PATH = os.path.join(CONF_DIR, "store.log")
REFRESH_SH = os.path.join(HOME, "linuxbox-refresh-desktop.sh")

CATS = [
    ("all", "全部"),
    ("dev", "开发"),
    ("office", "办公"),
    ("media", "影音"),
    ("net", "网络"),
    ("gfx", "图形"),
    ("sys", "系统"),
    ("installed", "已安装"),
]


# ---------------------------------------------------------------- 基础工具
def read_text(path, default=""):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return f.read().strip()
    except Exception:
        return default


def detect_backend():
    if shutil.which("pacman"):
        return "pacman"
    if shutil.which("apt-get"):
        return "apt"
    return "none"


def distro_label():
    name = ""
    for line in read_text("/etc/os-release").splitlines():
        if line.startswith("PRETTY_NAME="):
            name = line.split("=", 1)[1].strip().strip('"')
            break
    if "Arch" in name or "Cachy" in name:
        return "CachyOS（Arch Linux ARM）"
    if "Mint" in name:
        return "Linux Mint"
    if "Ubuntu" in name:
        return "Ubuntu"
    return name or "Linux"


def rgb_of(hex_color):
    h = (hex_color or "").strip().lstrip("#")
    if len(h) == 3:
        h = "".join(c * 2 for c in h)
    try:
        return int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
    except Exception:
        return 248, 136, 37


def lum(rgb):
    return (0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2]) / 255.0


def try_log(text):
    try:
        with open(LOG_PATH, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S ") + text + "\n")
    except Exception:
        pass


DPI = 120
try:
    DPI = int(read_text(os.path.join(CONF_DIR, "dpi"), "144") or 144)
except Exception:
    DPI = 144
if DPI < 72:
    DPI = 144
HIDPI = max(1.0, DPI / 96.0)
ACCENT = read_text(os.path.join(CONF_DIR, "accent"), "#F88825") or "#F88825"
ACCENT_FG = "#0b1220" if lum(rgb_of(ACCENT)) > 0.62 else "#ffffff"

CSS_TMPL = """
window { background-color: #0e1016; }
headerbar {
  background: #12141b; background-image: none; border: none;
  border-bottom: 1px solid rgba(255,255,255,0.07);
  min-height: 72px; padding: 0 14px; box-shadow: none;
}
headerbar .store-title { color: #ffffff; font-size: 14.5pt; font-weight: 700; }
headerbar .store-sub { color: #8b93a3; font-size: 9pt; }
entry.search {
  background: #1b1f29; color: #eef1f6; border: 1px solid rgba(255,255,255,0.10);
  border-radius: 21px; padding: 0 18px; min-height: 42px; min-width: 420px;
  font-size: 11pt; box-shadow: none;
}
entry.search:focus { border-color: %(accent)s; }
button.chip {
  background: #171a23; color: #c9d0dc; border: 1px solid rgba(255,255,255,0.08);
  border-radius: 21px; padding: 0 20px; min-height: 42px; font-size: 10.5pt;
  box-shadow: none; text-shadow: none;
}
button.chip:hover { background: #20242f; }
button.chip-active {
  background: %(accent)s; color: %(accent_fg)s; font-weight: 700;
  border-color: %(accent)s;
}
button.headbtn {
  background: #1b1f29; color: #d6dbe5; border: 1px solid rgba(255,255,255,0.10);
  border-radius: 18px; padding: 0 16px; min-height: 38px; font-size: 10pt;
  box-shadow: none; text-shadow: none; margin-right: 10px;
}
button.headbtn:hover { background: #232836; }
box.card {
  background: #161922; border: 1px solid rgba(255,255,255,0.055);
  border-radius: 16px; padding: 12px 18px;
}
label.app-name { color: #f2f5fa; font-size: 12.5pt; font-weight: 700; }
label.app-desc { color: #929baa; font-size: 10pt; }
label.app-meta { color: #6d7687; font-size: 9pt; }
label.section { color: #aeb7c6; font-size: 11pt; font-weight: 700; }
button.primary {
  background: %(accent)s; color: %(accent_fg)s; border: none; border-radius: 14px;
  padding: 0 24px; min-height: 44px; min-width: 82px; font-size: 10.5pt; font-weight: 700;
  box-shadow: none; text-shadow: none;
}
button.primary:hover { background: %(accent)s; }
button.primary:disabled { background: #2a2f3b; color: #808a9b; }
button.ghost {
  background: transparent; color: %(accent)s; border: 1px solid %(accent)s;
  border-radius: 14px; padding: 0 20px; min-height: 44px; min-width: 70px;
  font-size: 10.5pt; font-weight: 700; box-shadow: none; text-shadow: none;
}
button.danger {
  background: transparent; color: #8d96a6; border: 1px solid rgba(255,255,255,0.13);
  border-radius: 14px; padding: 0 16px; min-height: 44px; font-size: 10pt;
  box-shadow: none; text-shadow: none;
}
button.danger:hover { color: #ff8a8a; border-color: #ff8a8a; }
button.done {
  background: transparent; color: #6f7889; border: 1px solid rgba(255,255,255,0.08);
  border-radius: 14px; padding: 0 20px; min-height: 44px; font-size: 10pt; box-shadow: none;
}
textview.log, textview.log text { background-color: #0a0c11; color: #b5bfce; font-size: 9pt; }
label.status { color: #aab3c2; font-size: 10pt; }
label.empty { color: #6f7889; font-size: 11pt; }
scrollbar slider { min-width: 12px; min-height: 12px; border-radius: 6px; background: rgba(255,255,255,0.20); }
scrollbar { background: transparent; border: none; }
window.dlg { background-color: transparent; }
box.dlg-card {
  background: #161922; border: 1px solid rgba(255,255,255,0.09); border-radius: 20px;
  padding: 26px 28px 20px 28px;
}
label.dlg-title { color: #f2f5fa; font-size: 13pt; font-weight: 700; }
label.dlg-body { color: #9aa3b2; font-size: 10.5pt; }
button.dlg-ok {
  background: %(accent)s; color: %(accent_fg)s; border: none; border-radius: 14px;
  padding: 0 26px; min-height: 46px; min-width: 96px; font-size: 10.5pt; font-weight: 700;
  box-shadow: none; text-shadow: none;
}
button.dlg-danger {
  background: #e5484d; color: #ffffff; border: none; border-radius: 14px;
  padding: 0 26px; min-height: 46px; min-width: 96px; font-size: 10.5pt; font-weight: 700;
  box-shadow: none; text-shadow: none;
}
button.dlg-cancel {
  background: transparent; color: #c9d0dc; border: 1px solid rgba(255,255,255,0.16);
  border-radius: 14px; padding: 0 24px; min-height: 46px; min-width: 86px; font-size: 10.5pt;
  box-shadow: none; text-shadow: none;
}
button.dlg-cancel:hover { background: rgba(255,255,255,0.06); }
"""


class StoreDialog(Gtk.Window):
    """与商城同风格的深色弹窗（无系统标题栏、圆角卡片、强调色主按钮）"""

    def __init__(self, parent, title, body, ok_text="知道了", cancel_text=None, danger=False):
        Gtk.Window.__init__(self, type=Gtk.WindowType.TOPLEVEL, transient_for=parent, modal=True)
        self.set_decorated(False)
        self.set_resizable(False)
        self.set_position(Gtk.WindowPosition.CENTER_ON_PARENT)
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        self.set_name("dlg")
        self.get_style_context().add_class("dlg")
        screen = self.get_screen()
        visual = screen.get_rgba_visual()
        if visual is not None:
            self.set_visual(visual)
            self.set_app_paintable(True)
        self.resp = Gtk.ResponseType.NONE
        self._loop = GLib.MainLoop()

        card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        card.get_style_context().add_class("dlg-card")
        t = Gtk.Label(label=title)
        t.set_xalign(0)
        t.get_style_context().add_class("dlg-title")
        b = Gtk.Label(label=body)
        b.set_xalign(0)
        b.set_line_wrap(True)
        b.set_max_width_chars(42)
        b.get_style_context().add_class("dlg-body")
        card.pack_start(t, False, False, 0)
        card.pack_start(b, False, False, 0)

        row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=12)
        row.set_halign(Gtk.Align.END)
        row.set_margin_top(16)
        if cancel_text:
            c = Gtk.Button(label=cancel_text)
            c.get_style_context().add_class("dlg-cancel")
            c.connect("clicked", lambda *_: self._done(Gtk.ResponseType.CANCEL))
            row.pack_start(c, False, False, 0)
        o = Gtk.Button(label=ok_text)
        o.get_style_context().add_class("dlg-danger" if danger else "dlg-ok")
        o.connect("clicked", lambda *_: self._done(Gtk.ResponseType.OK))
        row.pack_start(o, False, False, 0)
        card.pack_start(row, False, False, 0)
        self.add(card)

        self.connect("key-press-event", self._on_key)
        self._closed = False
        self.connect("destroy", self._on_destroy)
        self.connect("delete-event", lambda *_: self._done(Gtk.ResponseType.CANCEL))

    def _on_key(self, _w, ev):
        if Gdk.keyval_name(ev.keyval) == "Escape":
            self._done(Gtk.ResponseType.CANCEL)
        return False

    def _on_destroy(self, *_a):
        self._closed = True
        self._done(Gtk.ResponseType.NONE)

    def _done(self, resp):
        if self.resp == Gtk.ResponseType.NONE and resp != Gtk.ResponseType.NONE:
            self.resp = resp
        try:
            self._loop.quit()
        except Exception:
            pass

    def run(self):
        self.show_all()
        self.present()
        self._loop.run()
        if not self._closed:
            self.destroy()
        return self.resp


def load_catalog():
    raw = []
    try:
        with open(CATALOG_PATH, "r", encoding="utf-8") as f:
            raw = json.load(f)
    except Exception as e:
        try_log("catalog load fail: %r" % (e,))
        raw = []
    out = []
    for r in raw:
        out.append(normalize(r))
    return out


def normalize(raw):
    pac = (raw.get("pacman") or "").strip()
    apt = (raw.get("apt") or "").strip()
    return {
        "id": raw.get("id") or raw.get("name", ""),
        "name": raw.get("name", ""),
        "desc": raw.get("desc", ""),
        "cat": raw.get("cat", "sys"),
        "icon": raw.get("icon") or "package-x-generic",
        "pkgs": {"pacman": pac, "apt": apt},
        "probe": list(raw.get("probe") or []),
        "run": raw.get("run", "") or "",
        "note": raw.get("note", "") or "",
        "special": pac.startswith("@") or apt.startswith("@"),
        "source": "catalog",
    }


def make_repo_item(pkg, desc):
    return {
        "id": "repo:" + pkg,
        "name": pkg,
        "desc": desc or "系统软件源里的软件包",
        "cat": "repo",
        "icon": "package-x-generic",
        "pkgs": {"pacman": pkg, "apt": pkg},
        "probe": [],
        "run": "",
        "note": "来自系统软件源",
        "special": False,
        "source": "repo",
    }


# ---------------------------------------------------------------- 商城窗口
class Store(Gtk.Window):
    def __init__(self):
        Gtk.Window.__init__(self, title="掌上软件商城")
        self.set_icon_name("system-software-install")
        self.set_name("store")
        self.set_default_size(1560, 980)
        self.set_size_request(1080, 680)
        self.set_position(Gtk.WindowPosition.CENTER)

        self.backend = detect_backend()
        self.catalog = load_catalog()
        self.cat = "all"
        self.query = ""
        self.search_results = []
        self.search_token = 0
        self.installed_pkgs = None
        self.busy = False
        self.busy_started = 0.0
        self.installing_id = ""
        self.refreshing = False

        self._build_css()
        self._build_ui()
        self.connect("destroy", Gtk.main_quit)

        GLib.timeout_add_seconds(1, self._tick)
        self.rebuild()

    # ---------- 样式 ----------
    def _build_css(self):
        prov = Gtk.CssProvider()
        prov.load_from_data((CSS_TMPL % {"accent": ACCENT, "accent_fg": ACCENT_FG}).encode("utf-8"))
        Gtk.StyleContext.add_provider_for_screen(
            Gdk.Screen.get_default(), prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

    # ---------- 界面 ----------
    def _build_ui(self):
        hb = Gtk.HeaderBar()
        hb.set_show_close_button(True)
        hb.set_decoration_layout(":minimize,maximize,close")
        tbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        tbox.set_valign(Gtk.Align.CENTER)
        self.title_lbl = Gtk.Label(label="掌上软件商城")
        self.title_lbl.get_style_context().add_class("store-title")
        self.title_lbl.set_halign(Gtk.Align.START)
        self.sub_lbl = Gtk.Label(label="")
        self.sub_lbl.get_style_context().add_class("store-sub")
        self.sub_lbl.set_halign(Gtk.Align.START)
        tbox.pack_start(self.title_lbl, False, False, 0)
        tbox.pack_start(self.sub_lbl, False, False, 0)
        hb.set_custom_title(tbox)

        self.entry = Gtk.Entry()
        self.entry.get_style_context().add_class("search")
        self.entry.set_placeholder_text("搜索软件：python、浏览器、截图…")
        self.entry.set_icon_from_icon_name(Gtk.EntryIconPosition.PRIMARY, "system-search-symbolic")
        self.entry.connect("changed", self._on_search_changed)
        self.entry.set_valign(Gtk.Align.CENTER)
        hb.pack_end(self.entry)

        self.log_btn = Gtk.Button(label="安装日志")
        self.log_btn.get_style_context().add_class("headbtn")
        self.log_btn.set_valign(Gtk.Align.CENTER)
        self.log_btn.connect("clicked", self._toggle_log)
        hb.pack_end(self.log_btn)
        self.set_titlebar(hb)

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        self.add(root)

        # 分类
        chipbar = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        chipbar.set_margin_start(22)
        chipbar.set_margin_end(22)
        chipbar.set_margin_top(14)
        chipbar.set_margin_bottom(6)
        self.chips = {}
        for key, label in CATS:
            b = Gtk.Button(label=label)
            b.get_style_context().add_class("chip")
            b.connect("clicked", self._on_chip, key)
            chipbar.pack_start(b, False, False, 0)
            self.chips[key] = b
        root.pack_start(chipbar, False, False, 0)

        # 列表
        sc = Gtk.ScrolledWindow()
        sc.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        sc.set_overlay_scrolling(False)
        sc.set_vexpand(True)
        sc.set_margin_start(18)
        sc.set_margin_end(18)
        self.listbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        self.listbox.set_margin_top(8)
        self.listbox.set_margin_bottom(14)
        sc.add(self.listbox)
        root.pack_start(sc, True, True, 0)

        # 日志面板
        self.revealer = Gtk.Revealer()
        self.revealer.set_transition_type(Gtk.RevealerTransitionType.SLIDE_UP)
        self.revealer.set_reveal_child(False)
        lbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        lbox.set_margin_start(18)
        lbox.set_margin_end(18)
        lbox.set_margin_top(4)
        lscroll = Gtk.ScrolledWindow()
        lscroll.set_policy(Gtk.PolicyType.AUTOMATIC, Gtk.PolicyType.AUTOMATIC)
        lscroll.set_size_request(-1, 150)
        self.logview = Gtk.TextView()
        self.logview.get_style_context().add_class("log")
        self.logview.set_editable(False)
        self.logview.set_cursor_visible(False)
        self.logview.set_wrap_mode(Gtk.WrapMode.WORD_CHAR)
        self.logview.set_left_margin(12)
        self.logview.set_right_margin(12)
        self.logview.set_top_margin(8)
        self.logview.set_bottom_margin(8)
        lscroll.add(self.logview)
        lbox.pack_start(lscroll, True, True, 0)
        self.revealer.add(lbox)
        root.pack_start(self.revealer, False, False, 0)

        # 状态栏
        bar = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        bar.set_margin_start(24)
        bar.set_margin_end(24)
        bar.set_margin_top(8)
        bar.set_margin_bottom(12)
        self.spinner = Gtk.Spinner()
        self.status = Gtk.Label(label="就绪")
        self.status.get_style_context().add_class("status")
        self.status.set_halign(Gtk.Align.START)
        self.status.set_ellipsize(Pango.EllipsizeMode.END)
        self.status.set_hexpand(True)
        bar.pack_start(self.spinner, False, False, 0)
        bar.pack_start(self.status, True, True, 0)
        self.net_lbl = Gtk.Label(label="国内镜像源已配置")
        self.net_lbl.get_style_context().add_class("status")
        bar.pack_end(self.net_lbl, False, False, 0)
        root.pack_start(bar, False, False, 0)

    # ---------- 状态 ----------
    def set_status(self, text, busy=False):
        self.status.set_text(text)
        if busy:
            self.spinner.start()
        else:
            self.spinner.stop()

    def _tick(self):
        # 安装过程中的秒表提示
        if self.busy:
            n = int(time.time() - self.busy_started)
            self.net_lbl.set_text("已用时 %d:%02d" % (n // 60, n % 60))
        else:
            self.net_lbl.set_text("国内镜像源已配置")
        return True

    # ---------- 面板 / 日志 ----------
    def _toggle_log(self, *_):
        self.revealer.set_reveal_child(not self.revealer.get_reveal_child())

    def log_clear(self):
        self.logview.get_buffer().set_text("")

    def log_append(self, line):
        buf = self.logview.get_buffer()
        end = buf.get_end_iter()
        buf.insert(end, line + "\n")
        mark = buf.get_insert()
        buf.place_cursor(buf.get_end_iter())
        self.logview.scroll_to_mark(mark, 0.0, False, 0.0, 1.0)

    # ---------- 已安装判断 ----------
    def load_installed_pkgs(self):
        try:
            if self.backend == "pacman":
                out = subprocess.run(["pacman", "-Qq"], stdout=subprocess.PIPE,
                                     stderr=subprocess.DEVNULL, timeout=20,
                                     encoding="utf-8", errors="replace").stdout
            elif self.backend == "apt":
                out = subprocess.run(["dpkg-query", "-W", "-f=${Package}\n"],
                                     stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                     timeout=20, encoding="utf-8", errors="replace").stdout
            else:
                out = ""
            self.installed_pkgs = set(x.strip() for x in out.splitlines() if x.strip())
        except Exception as e:
            try_log("load_installed_pkgs fail %r" % (e,))
            self.installed_pkgs = set()

    def is_installed(self, item):
        if item["source"] == "catalog":
            if item["special"]:
                return all(os.path.exists(p) for p in item["probe"])
            return any(os.path.exists(p) for p in item["probe"])
        if self.installed_pkgs is None:
            self.load_installed_pkgs()
        return item["name"] in (self.installed_pkgs or set())

    # ---------- 过滤 / 重建 ----------
    def filtered_catalog(self):
        q = self.query.lower().strip()
        out = []
        for it in self.catalog:
            if self.cat == "installed":
                if not self.is_installed(it):
                    continue
            elif self.cat != "all" and it["cat"] != self.cat:
                continue
            if q:
                hay = " ".join([it["name"], it["desc"], it["pkgs"].get("pacman", ""), it["pkgs"].get("apt", "")]).lower()
                if q not in hay:
                    continue
            out.append(it)
        return out

    def rebuild(self):
        for ch in list(self.listbox.get_children()):
            self.listbox.remove(ch)

        for key, b in self.chips.items():
            ctx = b.get_style_context()
            if key == self.cat:
                ctx.add_class("chip-active")
                ctx.remove_class("chip")
            else:
                ctx.add_class("chip")
                ctx.remove_class("chip-active")

        items = self.filtered_catalog()
        inst = sum(1 for it in self.catalog if self.is_installed(it))
        sub = "%s · %s 源 · 已装 %d / %d" % (
            distro_label(),
            "pacman" if self.backend == "pacman" else ("apt" if self.backend == "apt" else "无"),
            inst, len(self.catalog))
        self.sub_lbl.set_text(sub)

        for it in items:
            self.listbox.pack_start(self.make_row(it), False, False, 0)
        if not items:
            tip = "这个分类下还没有装任何软件，去「全部」里逛逛吧" if self.cat == "installed" else "没有找到匹配的软件"
            empty = Gtk.Label(label=tip)
            empty.get_style_context().add_class("empty")
            empty.set_margin_top(30)
            self.listbox.pack_start(empty, False, False, 0)

        show_repo = len(self.query.strip()) >= 2
        if show_repo:
            sec = Gtk.Label(label="系统软件源里的其他结果%s" % ("（%d 个）" % len(self.search_results) if self.search_results else "（搜索中…）"))
            sec.get_style_context().add_class("section")
            sec.set_halign(Gtk.Align.START)
            sec.set_margin_top(10)
            sec.set_margin_start(6)
            self.listbox.pack_start(sec, False, False, 0)
            for it in self.search_results:
                self.listbox.pack_start(self.make_row(it), False, False, 0)

        self.listbox.show_all()

    # ---------- 行 ----------
    def icon_widget(self, name, size=46):
        theme = Gtk.IconTheme.get_default()
        use = name if (name and theme is not None and theme.has_icon(name)) else "package-x-generic"
        if theme is not None and not theme.has_icon(use):
            use = "application-x-executable"
        img = Gtk.Image.new_from_icon_name(use, Gtk.IconSize.DIALOG)
        img.set_pixel_size(int(round(size * HIDPI)))
        img.set_valign(Gtk.Align.CENTER)
        return img

    def make_row(self, item):
        row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=16)
        row.get_style_context().add_class("card")
        row.set_size_request(-1, 86)

        row.pack_start(self.icon_widget(item.get("icon")), False, False, 0)

        tbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        tbox.set_valign(Gtk.Align.CENTER)
        tbox.set_hexpand(True)
        name = Gtk.Label(label=item["name"])
        name.get_style_context().add_class("app-name")
        name.set_halign(Gtk.Align.START)
        name.set_ellipsize(Pango.EllipsizeMode.END)
        desc = Gtk.Label(label=item["desc"])
        desc.get_style_context().add_class("app-desc")
        desc.set_halign(Gtk.Align.START)
        desc.set_ellipsize(Pango.EllipsizeMode.END)
        tbox.pack_start(name, False, False, 0)
        tbox.pack_start(desc, False, False, 0)

        installed = self.is_installed(item)
        meta_bits = []
        if item["source"] == "catalog":
            pkg = item["pkgs"].get(self.backend) or item["pkgs"].get("pacman", "")
            if pkg and not pkg.startswith("@"):
                meta_bits.append("包名 " + pkg.split()[0] + (" 等 %d 个" % len(pkg.split()) if len(pkg.split()) > 1 else ""))
            if item.get("note"):
                meta_bits.append(item["note"])
        else:
            meta_bits.append(item.get("note") or "来自系统软件源")
        if meta_bits:
            meta = Gtk.Label(label=" · ".join(meta_bits))
            meta.get_style_context().add_class("app-meta")
            meta.set_halign(Gtk.Align.START)
            meta.set_ellipsize(Pango.EllipsizeMode.END)
            tbox.pack_start(meta, False, False, 0)
        row.pack_start(tbox, True, True, 0)

        actions = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        actions.set_valign(Gtk.Align.CENTER)

        if self.installing_id == item["id"]:
            spin = Gtk.Spinner()
            spin.start()
            lbl = Gtk.Label(label="安装中…")
            lbl.get_style_context().add_class("app-desc")
            actions.pack_start(spin, False, False, 4)
            actions.pack_start(lbl, False, False, 4)
        elif installed:
            if item.get("run"):
                b = Gtk.Button(label="打开")
                b.get_style_context().add_class("ghost")
                b.connect("clicked", self._on_run, item)
                actions.pack_start(b, False, False, 0)
            else:
                b = Gtk.Button(label="已安装")
                b.get_style_context().add_class("done")
                b.set_sensitive(False)
                actions.pack_start(b, False, False, 0)
            if not item["special"]:
                ub = Gtk.Button(label="卸载")
                ub.get_style_context().add_class("danger")
                ub.connect("clicked", self._on_uninstall, item)
                actions.pack_start(ub, False, False, 0)
        else:
            b = Gtk.Button(label="安装")
            b.get_style_context().add_class("primary")
            b.connect("clicked", self._on_install, item)
            actions.pack_start(b, False, False, 0)
        row.pack_end(actions, False, False, 0)
        return row

    # ---------- 交互 ----------
    def _on_chip(self, _b, key):
        self.cat = key
        self.rebuild()

    def _on_search_changed(self, entry):
        self.query = entry.get_text() or ""
        self.rebuild()
        self.search_token += 1
        token = self.search_token
        if len(self.query.strip()) < 2:
            self.search_results = []
            self.rebuild()
            return
        GLib.timeout_add(450, self._kick_repo_search, token)

    def _kick_repo_search(self, token):
        if token != self.search_token:
            return False
        q = self.query.strip()
        if len(q) < 2 or self.backend == "none":
            return False
        threading.Thread(target=self._repo_search, args=(q, token), daemon=True).start()
        return False

    def _repo_search(self, q, token):
        items = []
        try:
            if self.backend == "pacman":
                out = subprocess.run(["pacman", "-Ss", q], stdout=subprocess.PIPE,
                                     stderr=subprocess.DEVNULL, timeout=25,
                                     encoding="utf-8", errors="replace").stdout
                cur = None
                for line in out.splitlines():
                    if not line.strip():
                        continue
                    if not line.startswith(" "):
                        m = re.match(r"^\S+/(\S+)\s+\S+", line)
                        cur = {"pkg": m.group(1), "desc": ""} if m else None
                    elif cur is not None:
                        cur["desc"] = line.strip()
                        items.append(make_repo_item(cur["pkg"], cur["desc"]))
                        cur = None
                        if len(items) >= 24:
                            break
            else:
                out = subprocess.run(["apt-cache", "search", q], stdout=subprocess.PIPE,
                                     stderr=subprocess.DEVNULL, timeout=25,
                                     encoding="utf-8", errors="replace").stdout
                for line in out.splitlines():
                    if " - " not in line:
                        continue
                    pkg, desc = line.split(" - ", 1)
                    pkg = pkg.strip()
                    if not re.match(r"^[a-z0-9][a-z0-9+.\-]+$", pkg):
                        continue
                    items.append(make_repo_item(pkg, desc.strip()))
                    if len(items) >= 24:
                        break
        except Exception as e:
            try_log("repo search fail %r" % (e,))
        GLib.idle_add(self._apply_repo_results, token, items)

    def _apply_repo_results(self, token, items):
        if token != self.search_token:
            return False
        known = set()
        for it in self.catalog:
            for v in it["pkgs"].values():
                for p in (v or "").split():
                    known.add(p)
        self.search_results = [it for it in items if it["name"] not in known]
        self.rebuild()
        return False

    def _on_run(self, _b, item):
        run = item.get("run") or ""
        if not run:
            return
        try:
            env = os.environ.copy()
            env.setdefault("DISPLAY", ":1")
            env.setdefault("HOME", HOME)
            env.setdefault("LANG", "zh_CN.UTF-8")
            subprocess.Popen(run.split(), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             stdin=subprocess.DEVNULL, start_new_session=True, env=env, cwd=HOME)
            self.set_status("已启动：" + item["name"])
            try_log("run %s" % run)
        except Exception as e:
            self.alert("启动失败", "%s\n%r" % (item["name"], e))

    # ---------- 安装 ----------
    def _on_install(self, _b, item):
        if self.busy:
            self.alert("正在安装", "上一个安装任务还在进行中，请稍候：%s" % self.installing_id)
            return
        if self.backend == "none":
            self.alert("无法安装", "当前系统里找不到 pacman 或 apt-get")
            return
        # 1.14.0：目录里有些软件只在某个包管理器的源里有（比如 Blender 只有 apt 系有，Arch Linux ARM 没有）
        if not item["special"] and not (item["pkgs"].get(self.backend) or "").strip():
            self.alert("当前系统装不了：" + item["name"],
                       "这个软件在当前系统的源里没有包。\n（Blender 请切到 Ubuntu / Linux Mint 系统，在「软件商城 → 图形」里安装）")
            return
        self.busy = True
        self.busy_started = time.time()
        self.installing_id = item["id"]
        self.log_clear()
        self.revealer.set_reveal_child(True)
        self.set_status("准备安装：%s …" % item["name"], busy=True)
        self.rebuild()
        threading.Thread(target=self._do_install, args=(item,), daemon=True).start()

    def _install_cmds(self, item):
        if item["special"]:
            return [["bash", os.path.join(HOME, "install-vscode.sh")]]
        pkgs = item["pkgs"].get(self.backend) or ""
        if self.backend == "pacman":
            return [["bash", "-c",
                     "pacman -Sy --noconfirm >/dev/null 2>&1; exec pacman -S --noconfirm --needed " + pkgs]]
        return [["bash", "-c",
                 "export DEBIAN_FRONTEND=noninteractive; apt-get update -qq >/dev/null 2>&1; "
                 "exec apt-get install -y --no-install-recommends " + pkgs]]

    def _remove_cmds(self, item):
        pkgs = item["pkgs"].get(self.backend) or ""
        if self.backend == "pacman":
            return [["bash", "-c", "exec pacman -Rns --noconfirm " + pkgs]]
        return [["bash", "-c", "export DEBIAN_FRONTEND=noninteractive; exec apt-get remove -y " + pkgs]]

    def _stream(self, cmds):
        """顺序执行命令，把输出逐行送到界面。返回 (rc, 最后若干行)。"""
        tail = []
        rc = 0
        for cmd in cmds:
            try:
                p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                     stdin=subprocess.DEVNULL, cwd="/", bufsize=1,
                                     encoding="utf-8", errors="replace",
                                     env=dict(os.environ, LANG="C.UTF-8", LC_ALL="C.UTF-8"))
            except Exception as e:
                return 127, [repr(e)]
            for raw in iter(p.stdout.readline, ""):
                for line in raw.replace("\r", "\n").split("\n"):
                    s = line.rstrip()
                    if not s:
                        continue
                    tail.append(s)
                    if len(tail) > 12:
                        tail.pop(0)
                    GLib.idle_add(self._log_and_status, s)
            p.wait()
            rc = p.returncode
            if rc != 0:
                break
        return rc, tail

    def _log_and_status(self, line):
        self.log_append(line)
        self.set_status(line[:120], busy=True)
        return False

    def _do_install(self, item):
        try_log("install %s via %s" % (item["id"], self.backend))
        rc, tail = self._stream(self._install_cmds(item))
        ok = rc == 0
        GLib.idle_add(self._finish, item, ok, rc, tail)
        return False

    def _finish(self, item, ok, rc, tail):
        self.busy = False
        self.installing_id = ""
        self.spinner.stop()
        if ok:
            self.log_append("")
            self.log_append("✓ %s 安装完成" % item["name"])
            self.set_status("✓ 已安装：%s" % item["name"])
            self.installed_pkgs = None
            self._refresh_desktop()
        else:
            self.set_status("✗ %s 安装失败（退出码 %s）" % (item["name"], rc))
            self.log_append("✗ 安装失败，退出码 %s" % rc)
            self.alert("安装失败：" + item["name"],
                       "退出码 %s\n\n%s" % (rc, "\n".join(tail[-8:]) if tail else "没有任何输出"))
        self.rebuild()
        return False

    def _refresh_desktop(self):
        if self.refreshing or not os.path.exists(REFRESH_SH):
            return

        def work():
            try:
                subprocess.run(["bash", REFRESH_SH], stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=60)
            except Exception:
                pass
            self.refreshing = False

        self.refreshing = True
        threading.Thread(target=work, daemon=True).start()

    # ---------- 卸载 ----------
    def _on_uninstall(self, _b, item):
        if self.busy:
            self.alert("请稍候", "有安装任务在进行中")
            return
        if item["special"]:
            return
        pkgs = (item["pkgs"].get(self.backend) or "").split()
        dlg = StoreDialog(self, "卸载 %s？" % item["name"],
                          "将移除软件包：%s\n只删软件本身，不会动你的个人文件。" % " ".join(pkgs),
                          ok_text="卸载", cancel_text="取消", danger=True)
        resp = dlg.run()
        if resp != Gtk.ResponseType.OK:
            return
        self.busy = True
        self.busy_started = time.time()
        self.revealer.set_reveal_child(True)
        self.set_status("正在卸载：%s …" % item["name"], busy=True)
        threading.Thread(target=self._do_remove, args=(item,), daemon=True).start()

    def _do_remove(self, item):
        rc, tail = self._stream(self._remove_cmds(item))
        GLib.idle_add(self._finish_remove, item, rc == 0, rc, tail)
        return False

    def _finish_remove(self, item, ok, rc, tail):
        self.busy = False
        self.spinner.stop()
        if ok:
            self.log_append("✓ 已卸载 %s" % item["name"])
            self.set_status("已卸载：%s" % item["name"])
            self.installed_pkgs = None
            self._refresh_desktop()
        else:
            self.set_status("✗ 卸载失败（退出码 %s）" % rc)
            self.alert("卸载失败：" + item["name"], "退出码 %s\n\n%s" % (rc, "\n".join(tail[-8:])))
        self.rebuild()
        return False

    # ---------- 弹窗 ----------
    def alert(self, title, body):
        StoreDialog(self, title, body, ok_text="知道了").run()


def main():
    try_log("store start")
    try:
        with open(os.path.join(CONF_DIR, "store.pid"), "w") as f:
            f.write(str(os.getpid()))
    except Exception:
        pass
    win = Store()
    # 1.28.0：和文件管理器对齐——商城也开成铺满，竖屏时自动变成窄长一列，
    # 不再是一块 1560×980 的居中窗口空着大半个屏幕
    win.maximize()
    win.show_all()
    # 支持带搜索词启动：store.py python  → 打开即搜 "python"
    if len(sys.argv) > 1:
        win.entry.set_text(" ".join(sys.argv[1:]))
    Gtk.main()
    return 0


if __name__ == "__main__":
    sys.exit(main())