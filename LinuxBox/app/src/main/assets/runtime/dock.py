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
import traceback

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GLib, GdkPixbuf  # noqa: E402

# DS-001~007：UI 层只依赖 Desktop Core 与 Integration Layer 的常量，
# 不再自己 ctypes / subprocess 操作 X11 与 Linux 命令。
from lds.core import get_core  # noqa: E402
from lds import eventbus as lds_ev  # noqa: E402
from lds.integration.x11 import IGNORE_TYPES_FIT  # noqa: E402

CORE = get_core()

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
/* DS-009：固定应用的运行指示与当前应用高亮（不新增 widget 高度也能区分） */
button.dockpin.running { background-color: rgba(248,136,37,0.16); }
button.dockpin.active { background-color: rgba(248,136,37,0.34); }
label.dockclock { color: rgba(255,255,255,0.96); }
image { -gtk-icon-style: regular; }
""" % (int(RADIUS), px(9)))

# DS-009：Dock 的窗口列表菜单（触控行高对齐顶栏菜单，深色底白字）
MENU_CSS = ("""
menu {
  background-color: rgba(24,26,32,0.99);
  border: 1px solid rgba(255,255,255,0.14);
  border-radius: %dpx;
  padding: %dpx;
  font-size: %dpx;
}
menu menuitem { border-radius: %dpx; padding: %dpx %dpx; min-height: %dpx; }
menu menuitem label { color: rgba(246,247,249,0.98); font-size: %dpx; }
menu menuitem:hover, menu menuitem:active { background-color: rgba(248,136,37,0.92); }
""" % (px(12), px(6), px(15), px(9), px(8), px(14), px(26), px(15)))
CSS = (CSS + MENU_CSS).encode("utf-8")

# DS-003/DS-005：固定应用来自 dock.json 的 pinned（空则用 AppRegistry 默认固定项）。
# 图标优先用自带的 dock-*.png（26.04 的 gdk-pixbuf 走 glycin/bwrap 沙箱，proot 里不可靠），
# 没有自带图标时退回 .desktop 的 Icon 字段经 AppRegistry 解析出的路径。
BUILTIN_ICONS = {
    "xfce4-appfinder": ("应用", "dock-app.png"),
    "lb-web": ("浏览器", "dock-web.png"),
    "lb-code": ("代码", "dock-code.png"),
    "lb-blender": ("3D 建模", "dock-blender.png"),
    "lb-files": ("文件", "dock-files.png"),
    "lb-term": ("终端", "dock-term.png"),
    "lb-store": ("软件", "dock-soft.png"),
    "lb-software": ("软件", "dock-soft.png"),
    "lb-settings": ("设置", "dock-set.png"),
}


def pinned_apps():
    """返回 [(app_id, label, icon_path_or_name)]，只含真实可启动的应用（不死图标）。"""
    reg = CORE.app_registry
    cfg = CORE.config
    pinned = list(cfg.get("dock", "pinned", []) or []) if cfg else []
    if not pinned:
        pinned = reg.default_pinned() if reg else []
    out = []
    for app_id in pinned:
        e = reg.get(app_id) if reg else None
        if e is None or not CORE.launcher.launchable(app_id):
            continue
        label, png = BUILTIN_ICONS.get(app_id, (e.name, None))
        icon = os.path.join(ICON_DIR, png) if png else (reg.resolve_icon(e.icon) if reg else None)
        out.append((app_id, label, icon))
    return out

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

AUTOFIT_MIN_W = 560
AUTOFIT_MIN_H = 420


# ---------------- X11（DS-001：委托给 Integration Layer） ----------------
# 1.34.0 这里是一整份 ctypes X11 封装；已抽到 lds/integration/x11.py，
# UI 只保留 X 这个名字，方法签名不变，成熟 autofit/strut 逻辑无需改动。
X = CORE.x11



# ---------------- 窗口枚举（DS-001：委托给 Integration Layer） ----------------
def run_out(args):
    """唯一命令入口：CommandAdapter（白名单 + 超时 + 降级）。"""
    r = CORE.commands.run(args)
    return r.out if r.ok else ""


def list_windows():
    """DS-009：窗口状态改为 WindowTracker 的内存快照（事件驱动），不再执行 xprop。"""
    return CORE.tracker_windows()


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

        # DS-009：必须在第一次 add_launcher 之前初始化引用表
        self._pin_btns = {}
        self._pin_dots = {}

        self.connect("realize", lambda *_: GLib.idle_add(self.reposition))
        self.connect("size-allocate", lambda *a: GLib.idle_add(self.reposition))
        self.connect("destroy", Gtk.main_quit)

        for app_id, label, icon in pinned_apps():
            self.add_launcher(app_id, label, icon)

        self.sep = Gtk.Separator(orientation=Gtk.Orientation.VERTICAL)
        self.sep.set_margin_start(px(6))
        self.sep.set_margin_end(px(6))
        self.sep.set_opacity(0.25)
        self.sep.set_no_show_all(True)
        self.box.pack_start(self.sep, False, False, 0)

        self.winbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=px(2))
        self.box.pack_start(self.winbox, False, False, 0)

        # DS-009：窗口状态事件订阅（引用表已在 box 之后初始化）
        CORE.events.subscribe(lds_ev.WINDOWS_CHANGED, self._on_windows_changed)
        CORE.events.subscribe(lds_ev.DOCK_STATE_CHANGED, self._on_windows_changed)

        # 1.15.0：时钟交给顶部菜单栏（macOS 的时间在右上角），Dock 里不再重复放
        self.clock = Gtk.Label()
        self.clock.get_style_context().add_class("dockclock")
        self.clock.set_no_show_all(True)

        self._win_sig = ""
        self._launch_sig = self._launcher_sig()
        self._tick_clock()
        # DS-009：不再每 800ms/2s 跑 xprop 轮询。低频 tick 只清 X11 事件队列（无子进程），
        # 真正状态变化由 tracker 发 WINDOWS_CHANGED 事件驱动 UI 重建。
        GLib.timeout_add(200, self._core_tick)
        self._update_pin_indicators()
        self.refresh_windows()
        GLib.timeout_add_seconds(RESCAN_SECONDS, self.rescan_launchers)
        log("start dpi=%d dock_h=%d icon=%d x11=%s tracker=%s"
            % (DPI, DOCK_H, ICON, X.ok,
               CORE.tracker.mode if CORE.tracker else "none"))

    # ---------- DS-009：事件驱动与 Dock 运行状态 ----------
    def _core_tick(self):
        """GLib 低频定时器：只消费 X11 事件队列，无事件时零子进程。"""
        try:
            CORE.tracker_tick()
            CORE.layout_tick()        # DS-013：档位变化广播 LAYOUT_CHANGED，不重启会话
            CORE.action_tick()        # DS-014：消费宿主手势/快捷键动作请求
            CORE.notification_tick()  # DS-015
            CORE.plugin_tick()        # DS-017
        except Exception:
            log("core tick fail", traceback.format_exc())
        return True

    def _on_windows_changed(self, name, **payload):
        GLib.idle_add(self._idle_refresh)
        return None

    def _idle_refresh(self):
        self.refresh_windows()
        return False

    def _update_pin_indicators(self):
        """固定图标的运行指示点与当前应用高亮，只改 CSS/可见性，不重建图标行。"""
        dm = CORE.dock_manager
        for app_id, btn in self._pin_btns.items():
            running = dm.is_running(app_id) if dm else False
            active = dm.is_active(app_id) if dm else False
            ctx = btn.get_style_context()
            if running:
                ctx.add_class("running")
            else:
                ctx.remove_class("running")
            if active:
                ctx.add_class("active")
            else:
                ctx.remove_class("active")
            dot = self._pin_dots.get(app_id)
            if dot is not None:
                dot.set_visible(bool(running))

    def _popup(self, menu, button):
        """触屏「按下即抬起」：延后 140ms 再弹，避免同次抬指立刻关掉菜单。"""
        menu.show_all()
        self._app_menu = menu

        def _do():
            try:
                menu.popup_at_widget(button, Gdk.Gravity.SOUTH_WEST,
                                     Gdk.Gravity.NORTH_WEST, None)
            except Exception:
                log("popup fail", traceback.format_exc())
            return False

        GLib.timeout_add(140, _do)

    def _on_launcher_clicked(self, app_id, button):
        """DS-009：一个应用多个窗口时先给窗口列表，否则直接启动。"""
        # DS-010：Dock 第一个「应用」图标改为打开自研 Launchpad（界面与固定项不变）
        if app_id == "xfce4-appfinder":
            CORE.open_launchpad()
            return
        # DS-012：Dock「设置」齿轮改为打开 LinuxBox 控制中心；
        # 控制中心模块降级时回退到原来的应用启动，保证入口永远不死。
        if app_id in ("lb-settings", "xfce4-settings-manager") and CORE.control_center:
            CORE.open_control_center()
            return
        dm = CORE.dock_manager
        wins = dm.windows_for(app_id) if dm else []
        if not wins:
            self.launch(app_id)
            return
        m = Gtk.Menu()
        for w in wins[:12]:
            it = Gtk.MenuItem(label="%s%s" % (w.get("title") or app_id,
                                              "  ●" if w.get("active") else ""))
            try:
                wid = int(w["id"], 16)
            except Exception:
                wid = 0
            it.connect("activate", lambda _w, x=wid: X.activate(x))
            m.append(it)
        m.append(Gtk.SeparatorMenuItem())
        it = Gtk.MenuItem(label="新建窗口")
        it.connect("activate", lambda *_: self.launch(app_id))
        m.append(it)
        self._popup(m, button)

    # ---------- 1.15.3：装完软件自动出现图标（DS-003 改由 AppRegistry 签名驱动） ----------
    @staticmethod
    def _launcher_sig():
        return tuple(a[0] for a in pinned_apps())

    def rescan_launchers(self):
        try:
            # 低频扫描 .desktop 索引，签名不变不重解析；不扫整个文件系统
            CORE.app_registry.refresh()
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
        """清掉图标行与分隔条，按当前固定应用重排；窗口按钮行一起换新的。"""
        self._pin_btns = {}
        self._pin_dots = {}
        for child in list(self.box.get_children()):
            self.box.remove(child)
        for app_id, label, icon in pinned_apps():
            self.add_launcher(app_id, label, icon)
        self._update_pin_indicators()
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
        # png 可以是自带图标名，也可以是 AppRegistry.resolve_icon 给出的绝对路径
        path = png if (png and os.path.isabs(png)) else os.path.join(ICON_DIR, png or "")
        if not path or not os.path.exists(path):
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

    def add_launcher(self, app_id, label, png):
        btn = Gtk.Button()
        btn.get_style_context().add_class("dockbtn")
        btn.get_style_context().add_class("dockpin")
        btn.set_relief(Gtk.ReliefStyle.NONE)
        btn.set_tooltip_text(label)
        img = self._png_image(png)
        if img is None:
            img = Gtk.Image.new_from_icon_name("application-x-executable", Gtk.IconSize.DIALOG)
            img.set_pixel_size(ICON)
        vb = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        vb.pack_start(img, False, False, 0)
        dot = Gtk.Label()
        dot.set_markup('<span foreground="#F88825" size="6000">\u25cf</span>')
        dot.set_no_show_all(True)
        vb.pack_start(dot, False, False, 0)
        btn.add(vb)
        btn.connect("clicked", lambda b, a=app_id: self._on_launcher_clicked(a, b))
        self.box.pack_start(btn, False, False, 0)
        self._pin_btns[app_id] = btn
        self._pin_dots[app_id] = dot

    @staticmethod
    def launch(app_id):
        """DS-004：Dock 点击只发 app_id，Exec 解析与进程创建全在 Core/Integration 层。"""
        r = CORE.launch(app_id)
        if r is None or not r.ok:
            log("launch fail", app_id, r.reason if r else "no-core")
            return False
        log("launch", app_id, "pid=", r.pid)
        return True

    # ---------- 窗口 ----------
    def refresh_windows(self):
        """DS-009：只消费 WindowTracker 的内存快照，签名不变不重建 UI。

        事件驱动：tracker 发 WINDOWS_CHANGED → _idle_refresh → 本函数；
        不再在 UI 定时器里执行 xprop，也不再自己触发 tick（避免事件递归）。
        """
        try:
            wins = CORE.tracker_windows()
            sig = CORE.windows.signature(wins)
            if sig != self._win_sig:
                self._win_sig = sig
                self.rebuild_windows(wins)
            self._update_pin_indicators()
            self.autofit(wins)
        except Exception:
            log("refresh fail", traceback.format_exc())
        return True

    # ---------- 新窗口铺满（1.15.6） ----------
    def _autofit_enabled(self):
        # 兼容 App 侧 Config 写的 autofit 纯文本开关；没有它再读 desktop.json
        try:
            with open(os.path.join(CONF_DIR, "autofit")) as f:
                return f.read().strip() != "0"
        except Exception:
            pass
        try:
            return bool(CORE.config.get("desktop", "autofit", True))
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
            if png is None:
                # DS-003：WM_CLASS 也能反查 AppRegistry 里 .desktop 的 Icon
                try:
                    e = CORE.app_registry.by_wm_class(w["cls"])
                    if e is not None:
                        png = CORE.app_registry.resolve_icon(e.icon)
                except Exception:
                    pass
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
