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
import traceback

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GLib, GdkPixbuf  # noqa: E402

# DS-001~007：UI 层只依赖 Desktop Core，不再自己 ctypes/subprocess 操作底层 Linux。
# lds 包由 Installer.ensureDock 铺到同一目录，startdock.sh 会设置 PYTHONPATH。
from lds.core import get_core  # noqa: E402
from lds import eventbus as lds_ev  # noqa: E402

CORE = get_core()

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


# ---------------- X11（DS-001：委托给 Integration Layer） ----------------
# 1.34.0 这里是一整份 ctypes X11 封装；已抽到 lds/integration/x11.py，
# UI 只保留 X 这个名字，所有方法签名不变，成熟菜单逻辑无需改动。
X = CORE.x11


def run_out(args):
    """唯一命令入口改为 CommandAdapter（白名单 + 超时 + 降级）。"""
    r = CORE.commands.run(args)
    return r.out if r.ok else ""


# DS-001：窗口枚举与 IGNORE_TYPES 由 lds.integration.x11.WindowSource 统一提供，
# 这里只保留同名入口，供菜单 / 排列 / 刷新逻辑继续调用。
def list_windows():
    """DS-009：改用 WindowTracker 的内存快照（事件驱动），菜单/排列不再执行 xprop。"""
    return CORE.tracker_windows()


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
    """DS-006：LinuxStatus 由 StatusProvider 从 /sys/class/net 采集（仍是真实状态）。"""
    try:
        st = CORE.status_provider.linux_status()
        return st.net_state, st.net_color
    except Exception:
        return "网络", "#B3B3B3"


def battery_state():
    """DS-006：宿主状态由 HostBridgeAdapter 读 App 写的文件，与 Linux 状态明确分开。

    1.25.0 起 StatusBridge 每 30 秒写一份 ~/.cache/linuxbox/status；
    容器里没有 upower / 可用电池 sysfs，读不到时返回 None 让顶栏留空。
    """
    try:
        hs = CORE.host_bridge.host_status()
        if not hs.available:
            return None
        return hs.battery, hs.charging, hs.volume
    except Exception:
        return None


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
        # DS-015：通知中心入口（右侧状态区的未读数徽标）
        self.notebtn = Gtk.Button()
        self.notebtn.get_style_context().add_class("mbbtn")
        self.notebtn.set_relief(Gtk.ReliefStyle.NONE)
        self.notelbl = Gtk.Label(label="通知")
        self.notelbl.get_style_context().add_class("mbtext")
        self.notebtn.add(self.notelbl)
        self.notebtn.connect("clicked", lambda *_: CORE.open_notification_center())
        self.box.pack_end(self.notebtn, False, False, 0)
        self.netlbl.set_margin_start(px(12))
        self.netlbl.set_margin_end(px(2))
        self.box.pack_end(self.netlbl, False, False, 0)
        self.box.pack_end(self.batlbl, False, False, 0)

        # 只在 realize 之后摆一次位（再挂 size-allocate 会和 set_size_request 互相触发死循环）
        self.connect("realize", lambda *_: GLib.timeout_add(200, self._place))
        self.connect("destroy", Gtk.main_quit)

        self._tick()
        # DS-009：窗口状态由 tracker 事件驱动；顶栏只留低频兜底刷新
        # （网络/电池/时钟，均无 shell 子进程），并驱动 X11 事件队列。
        CORE.events.subscribe(lds_ev.WINDOWS_CHANGED, self._on_windows_changed)
        CORE.events.subscribe(lds_ev.WINDOW_ACTIVATED, self._on_windows_changed)
        CORE.events.subscribe(lds_ev.WORKSPACE_CHANGED, self._on_windows_changed)
        CORE.events.subscribe(lds_ev.NOTIFICATIONS_CHANGED, self._on_notifications_changed)
        GLib.timeout_add(250, self._core_tick)
        GLib.timeout_add_seconds(5, self._refresh)
        GLib.timeout_add(1000, self._tick)
        self._refresh()
        log("start scale=%.2f bar=%d tracker=%s"
            % (SCALE, BAR_H, CORE.tracker.mode if CORE.tracker else "none"))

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
        # DS-010/011：自研应用启动器与窗口概览入口
        lp = Gtk.MenuItem(label="应用启动器")
        lp.connect("activate", lambda *_: CORE.open_launchpad())
        m.append(lp)
        ov = Gtk.MenuItem(label="窗口概览")
        ov.connect("activate", lambda *_: CORE.open_overview())
        m.append(ov)
        # DS-012：LinuxBox 自有控制中心（独立于 XFCE 设置）
        cc = Gtk.MenuItem(label="控制中心")
        cc.connect("activate", lambda *_: CORE.open_control_center())
        m.append(cc)
        # DS-015：通知中心入口
        nc = Gtk.MenuItem(label="通知中心")
        nc.connect("activate", lambda *_: CORE.open_notification_center())
        m.append(nc)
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
        """DS-006：请求文件走 HostBridgeAdapter（带 key 白名单与异常隔离）。"""
        ok = CORE.host_bridge.request(key)
        log("req", key, ok)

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
        """DS-004：候选命令仍按顺序探测，但真正启动走 ApplicationLauncher →
        CommandAdapter.spawn（shell=False），UI 不再自己 Popen。"""
        for c in cmds:
            exe = c if (os.path.isabs(c) and os.access(c, os.X_OK)) \
                else CORE.commands.available(c)
            if not exe:
                continue
            r = CORE.launcher.launch_argv([exe], reason="topbar-menu")
            if r.ok:
                return True
            log("launch fail", exe, r.reason)
        return False

    # ---------- 刷新（DS-009 事件驱动） ----------
    def _core_tick(self):
        try:
            CORE.tracker_tick()
            CORE.layout_tick()        # DS-013：档位变化广播 LAYOUT_CHANGED，不重启会话
            CORE.action_tick()        # DS-014：消费宿主手势/快捷键动作请求
            CORE.notification_tick()  # DS-015：过期清理 + 跨进程通知同步
            CORE.plugin_tick()        # DS-017：声明式插件钩子（异常隔离）
        except Exception:
            log("core tick fail", traceback.format_exc())
        return True

    def _on_notifications_changed(self, name=None, **kw):
        GLib.idle_add(self._update_notify_badge)
        return None

    def _update_notify_badge(self):
        try:
            n = CORE.notification_unread()
            show = n > 0 and bool(CORE.config.get("notifications", "show_badge", True))
            self.notelbl.set_text(("通知 (%d)" % min(n, 99)) if show else "通知")
        except Exception:
            pass
        return False

    def _on_windows_changed(self, name, **payload):
        GLib.idle_add(self._idle_refresh)
        return None

    def _idle_refresh(self):
        self._refresh()
        return False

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
            self._update_notify_badge()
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
