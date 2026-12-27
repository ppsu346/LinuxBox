#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 X11/EWMH Adapter + WindowSource；DS-008 扩展事件监听与属性读取。

从 1.34.0 的 dock.py / menubar.py 里抽出的成熟实现（ctypes X11 + xprop 枚举），
合并为一份；UI 只通过 Core 拿 X11Adapter 与 WindowSource，不自己 import ctypes/subprocess。

DS-008 起新增：
  - X11Adapter.select_root_events / pending / next_event / drain / watch_window
    用 XSelectInput + XPending/XNextEvent 监听 root 属性与子窗口结构变化，
    不再需要每隔几百毫秒执行 xprop；全部在 Integration 层，UI 不碰 ctypes；
  - X11Adapter.get_property 用 XGetWindowProperty 直接读 EWMH 属性（零子进程），
    读不到时 EWMHReader 自动回退到 WindowSource 的 xprop 路径；
  - X11Adapter.set_current_desktop 发 _NET_CURRENT_DESKTOP ClientMessage（不替代 xfwm4）。
"""
import ctypes
import ctypes.util
import re
import time
import traceback

# 不该出现在任务栏/窗口列表里的窗口类型
IGNORE_TYPES = ("_NET_WM_WINDOW_TYPE_DESKTOP", "_NET_WM_WINDOW_TYPE_DOCK",
                "_NET_WM_WINDOW_TYPE_TOOLBAR", "_NET_WM_WINDOW_TYPE_MENU",
                "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                "_NET_WM_WINDOW_TYPE_POPUP_MENU", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                "_NET_WM_WINDOW_TYPE_NOTIFICATION")

# DS-008：X11 事件掩码与事件类型（Xlib 常量，避免 magic number）
PROPERTY_CHANGE_MASK = 1 << 22
SUBSTRUCTURE_NOTIFY_MASK = 1 << 19
SUBSTRUCTURE_REDIRECT_MASK = 1 << 20
ROOT_EVENT_MASK = PROPERTY_CHANGE_MASK | SUBSTRUCTURE_NOTIFY_MASK
CLIENT_EVENT_MASK = SUBSTRUCTURE_REDIRECT_MASK | SUBSTRUCTURE_NOTIFY_MASK
PROPERTY_NOTIFY = 28
ANY_PROPERTY_TYPE = 0
EVENT_UNION_LONGS = 24          # XEvent union 在 LP64 上为 24 个 long（192 字节）
MAX_DRAIN_EVENTS = 64           # 单次 tick 最多处理的事件数，防止事件风暴卡住 UI

# SubstructureNotify：只取创建/销毁/映射/取消映射/重父。
# 故意排除 ConfigureNotify(22)/ConfigureRequest(23)/MapRequest(20)：拖动窗口时这些事件
# 高频出现，却不影响窗口列表与 EWMH 状态，交给 root 的 _NET_CLIENT_LIST 属性通知即可。
STRUCTURE_EVENT_TYPES = frozenset([16, 17, 18, 19, 21])
# 值得触发一次 EWMH 快照的 root 属性
ROOT_WATCH_ATOMS = frozenset([
    "_NET_CLIENT_LIST", "_NET_CLIENT_LIST_STACKING", "_NET_ACTIVE_WINDOW",
    "_NET_CURRENT_DESKTOP", "_NET_NUMBER_OF_DESKTOPS", "_NET_DESKTOP_NAMES",
    "_NET_WORKAREA", "_NET_SUPPORTED",
])
# 子窗口属性变化（watch_window 后由 PropertyNotify 上报）
WINDOW_WATCH_ATOMS = frozenset([
    "_NET_WM_NAME", "WM_NAME", "WM_CLASS", "_NET_WM_STATE",
    "_NET_WM_WINDOW_TYPE", "_NET_WM_DESKTOP", "_NET_WM_PID",
    "_NET_WM_ICON", "WM_HINTS", "WM_NORMAL_HINTS",
])

# autofit 不该动到的窗口类型（对话框、工具面板、通知）
IGNORE_TYPES_FIT = ("_NET_WM_WINDOW_TYPE_DIALOG", "_NET_WM_WINDOW_TYPE_UTILITY",
                    "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                    "_NET_WM_WINDOW_TYPE_MENU", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                    "_NET_WM_WINDOW_TYPE_POPUP_MENU",
                    "_NET_WM_WINDOW_TYPE_NOTIFICATION", "_NET_WM_WINDOW_TYPE_DESKTOP",
                    "_NET_WM_WINDOW_TYPE_DOCK")


class X11Adapter(object):
    """X11 ClientMessage 与 strut 属性。libX11 缺失时 ok=False，所有方法安全降级。"""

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

    # XAnyEvent 头（所有事件结构的前半段相同）；XPropertyEvent 再多 atom/time/state
    class _XAnyEvent(ctypes.Structure):
        _fields_ = [
            ("type", ctypes.c_int), ("serial", ctypes.c_ulong),
            ("send_event", ctypes.c_int), ("display", ctypes.c_void_p),
            ("window", ctypes.c_ulong),
        ]

    class _XPropertyEvent(ctypes.Structure):
        _fields_ = [
            ("type", ctypes.c_int), ("serial", ctypes.c_ulong),
            ("send_event", ctypes.c_int), ("display", ctypes.c_void_p),
            ("window", ctypes.c_ulong), ("atom", ctypes.c_ulong),
            ("time", ctypes.c_ulong), ("state", ctypes.c_int),
        ]

    def __init__(self, logger=None):
        self.ok = False
        self._logger = logger
        self.lib = None
        self.dpy = None
        self.root = 0
        self._atoms = {}
        self.events_ok = False
        self.props_ok = False
        self.error_handler_installed = False
        self._error_cb = None
        self._x_errors = 0
        try:
            name = ctypes.util.find_library("X11") or "libX11.so.6"
            self.lib = ctypes.CDLL(name)
            self.lib.XOpenDisplay.restype = ctypes.c_void_p
            self.dpy = self.lib.XOpenDisplay(None)
            if not self.dpy:
                self._log("XOpenDisplay failed")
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
            # 必须声明 argtypes：否则 ctypes 把 Display* 当 32 位 int 传，64 位进程段错误
            self.lib.XChangeProperty.restype = ctypes.c_int
            self.lib.XChangeProperty.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong,
                ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                ctypes.c_void_p, ctypes.c_int]
            self._declare_event_api()
            self._declare_property_api()
            self.ok = True
        except Exception:
            self._log("X11 init fail", traceback.format_exc())

    def _declare_event_api(self):
        try:
            self.lib.XSelectInput.restype = ctypes.c_int
            self.lib.XSelectInput.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_long]
            self.lib.XPending.restype = ctypes.c_int
            self.lib.XPending.argtypes = [ctypes.c_void_p]
            self.lib.XNextEvent.restype = ctypes.c_int
            self.lib.XNextEvent.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            self.events_ok = True
        except Exception:
            self._log("event api declare fail", traceback.format_exc())

    def _install_error_handler(self):
        """Xlib 默认错误处理器遇到 BadWindow 会直接 exit(1)。

        窗口可能在读取属性的瞬间被销毁；若不拦下，Dock/顶栏/自检进程都会被 X 协议错误
        终结。这里装一个只记录、返回 0 的 handler，让 XGetWindowProperty 正常返回失败，
        由 EWMHReader 回退 xprop。GTK 进程里 GDK 也会装自己的 handler（同样不 exit），
        两者互不冲突，谁后装谁生效。
        """
        try:
            self.lib.XSetErrorHandler.restype = ctypes.c_void_p
            self.lib.XSetErrorHandler.argtypes = [ctypes.c_void_p]
            proc = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)

            def _on_error(_dpy, _event):
                self._x_errors += 1
                return 0

            self._error_cb = proc(_on_error)      # 必须持有引用，防止回调被 GC
            self.lib.XSetErrorHandler(ctypes.cast(self._error_cb, ctypes.c_void_p))
            self.error_handler_installed = True
        except Exception:
            self._log("XSetErrorHandler fail", traceback.format_exc())

    def _declare_property_api(self):
        try:
            self.lib.XGetWindowProperty.restype = ctypes.c_int
            self.lib.XGetWindowProperty.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong,
                ctypes.c_long, ctypes.c_long, ctypes.c_int, ctypes.c_ulong,
                ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_int),
                ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_ulong),
                ctypes.POINTER(ctypes.c_void_p)]
            self.lib.XFree.restype = ctypes.c_int
            self.lib.XFree.argtypes = [ctypes.c_void_p]
            self.lib.XGetAtomName.restype = ctypes.c_void_p
            self.lib.XGetAtomName.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            self.props_ok = True
            self._install_error_handler()
        except Exception:
            self._log("property api declare fail", traceback.format_exc())

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def _send(self, win, msg_name, data0, mask, extra=None):
        atom = self.atom(msg_name)
        ev = self._ClientMsg()
        ctypes.memset(ctypes.byref(ev), 0, ctypes.sizeof(ev))
        ev.type = 33  # ClientMessage
        ev.send_event = 1
        ev.display = self.dpy
        ev.window = win
        ev.message_type = atom
        ev.format = 32
        ev.data[0] = data0
        for i, v in enumerate((extra or [])[:4]):
            ev.data[i + 1] = v
        self.lib.XSendEvent(self.dpy, self.root, 0, mask, ctypes.byref(ev))
        self.lib.XFlush(self.dpy)

    # ---------- DS-008：原子 / 属性 / 事件 ----------
    def atom(self, name):
        """XInternAtom 带缓存；只在 Integration 层调用。"""
        if not self.ok:
            return 0
        if name not in self._atoms:
            try:
                self._atoms[name] = self.lib.XInternAtom(
                    self.dpy, name.encode("utf-8") if isinstance(name, str) else name, 0)
            except Exception:
                return 0
        return self._atoms[name]

    def atom_name(self, atom):
        """XGetAtomName → 字符串（读 _NET_WM_STATE / _NET_WM_WINDOW_TYPE 用）。"""
        if not self.props_ok or not atom:
            return ""
        try:
            p = self.lib.XGetAtomName(self.dpy, atom)
            if not p:
                return ""
            s = ctypes.string_at(p).decode("utf-8", "replace")
            self.lib.XFree(p)
            return s
        except Exception:
            return ""

    def get_property(self, win, name, max_items=256):
        """XGetWindowProperty：零子进程读属性。

        返回 (values, text)：format=32 时 values 是 int 列表、text 为原子名列表；
        format=8 时 values=None、text 为解码后的字符串；失败返回 (None, None)。
        """
        if not self.ok or not self.props_ok:
            return None, None
        a = self.atom(name)
        if not a:
            return None, None
        actual_type = ctypes.c_ulong(0)
        actual_fmt = ctypes.c_int(0)
        nitems = ctypes.c_ulong(0)
        after = ctypes.c_ulong(0)
        data = ctypes.c_void_p(0)
        try:
            rc = self.lib.XGetWindowProperty(
                self.dpy, win, a, 0, max_items, 0, ANY_PROPERTY_TYPE,
                ctypes.byref(actual_type), ctypes.byref(actual_fmt),
                ctypes.byref(nitems), ctypes.byref(after), ctypes.byref(data))
            if rc != 0:
                return None, None
            fmt, n = actual_fmt.value, min(int(nitems.value), max_items)
            exists = actual_type.value != 0
            # 区分「属性不存在」(None, None) 与「属性存在但为空」([], []) —— 空桌面列表要靠它
            if not data.value or n == 0:
                if not exists:
                    return None, None
                return ([], []) if fmt == 32 else (None, "")
            if fmt == 32:
                arr = ctypes.cast(data, ctypes.POINTER(ctypes.c_long * n)).contents
                vals = [int(x) & 0xFFFFFFFF for x in arr]
                names = [self.atom_name(v) for v in vals] if actual_type.value == self.atom("ATOM") else []
                return vals, names
            if fmt == 8:
                return None, ctypes.string_at(data, n).decode("utf-8", "replace")
            return None, None
        except Exception:
            self._log("get_property fail", name, traceback.format_exc())
            return None, None
        finally:
            if data.value:
                try:
                    self.lib.XFree(data)
                except Exception:
                    pass

    def root_property(self, name, max_items=256):
        return self.get_property(self.root, name, max_items)

    def select_input(self, win, mask):
        if not self.ok or not self.events_ok:
            return False
        try:
            self.lib.XSelectInput(self.dpy, win, mask)
            return True
        except Exception:
            self._log("XSelectInput fail", hex(win), traceback.format_exc())
            return False

    def select_root_events(self):
        """监听 root 的 EWMH 属性变化与子窗口结构通知；失败时上层自动降级轮询。"""
        return self.select_input(self.root, ROOT_EVENT_MASK)

    def watch_window(self, wid):
        """让子窗口的 WM_NAME/_NET_WM_STATE 变化也发 PropertyNotify（不覆盖别的客户端掩码）。"""
        return self.select_input(wid, PROPERTY_CHANGE_MASK)

    def pending(self):
        if not self.ok or not self.events_ok:
            return 0
        try:
            return max(0, int(self.lib.XPending(self.dpy)))
        except Exception:
            return 0

    def next_event(self, check_pending=True):
        """取一个事件，返回 {type, window, atom, atom_name, state} 或 None。

        XNextEvent 本身是阻塞调用：默认先查 XPending，队列为空立即返回 None，
        保证任何调用方（含自检）都不会卡住 UI 线程 / 启动脚本。
        drain() 已经确认过队列，传 check_pending=False 省一次 XPending。
        """
        if not self.ok or not self.events_ok:
            return None
        if check_pending and self.pending() <= 0:
            return None
        try:
            buf = (ctypes.c_long * EVENT_UNION_LONGS)()
            self.lib.XNextEvent(self.dpy, ctypes.byref(buf))
            any_ev = ctypes.cast(buf, ctypes.POINTER(self._XAnyEvent)).contents
            out = {"type": int(any_ev.type), "window": int(any_ev.window),
                   "atom": 0, "atom_name": "", "state": 0}
            if out["type"] == PROPERTY_NOTIFY:
                pe = ctypes.cast(buf, ctypes.POINTER(self._XPropertyEvent)).contents
                out["atom"] = int(pe.atom)
                out["atom_name"] = self.atom_name(out["atom"])
                out["state"] = int(pe.state)
            return out
        except Exception:
            self._log("XNextEvent fail", traceback.format_exc())
            return None

    def drain(self, limit=MAX_DRAIN_EVENTS):
        """一次 tick 取完队列（有上限），返回事件列表。没有事件时不产生任何子进程。"""
        out = []
        if not self.events_ok:
            return out
        n = self.pending()
        while n > 0 and len(out) < limit:
            e = self.next_event(check_pending=False)
            if e is None:
                break
            out.append(e)
            n -= 1
        return out

    def set_current_desktop(self, index):
        """DS-008/011：_NET_CURRENT_DESKTOP ClientMessage 切工作区，仍由 xfwm4 执行。"""
        if not self.ok or index is None or index < 0:
            return False
        try:
            self._send(self.root, "_NET_CURRENT_DESKTOP", int(index),
                       CLIENT_EVENT_MASK, extra=[0])
            return True
        except Exception:
            self._log("set_current_desktop fail", traceback.format_exc())
            return False

    def set_showing_desktop(self, show=True):
        """DS-014：_NET_SHOWING_DESKTOP ClientMessage（同 wmctrl -k on），仍由 xfwm4 执行。"""
        if not self.ok:
            return False
        try:
            self._send(self.root, "_NET_SHOWING_DESKTOP", 1 if show else 0,
                       CLIENT_EVENT_MASK)
            return True
        except Exception:
            self._log("set_showing_desktop fail", traceback.format_exc())
            return False

    def activate(self, win):
        if not self.ok:
            return False
        try:
            self._send(win, "_NET_ACTIVE_WINDOW", 2, (1 << 20) | (1 << 19))
            self.lib.XRaiseWindow(self.dpy, win)
            self.lib.XFlush(self.dpy)
            return True
        except Exception:
            self._log("activate fail", traceback.format_exc())
            return False

    def close(self, win):
        if not self.ok:
            return False
        try:
            self._send(win, "_NET_CLOSE_WINDOW", 2, (1 << 20) | (1 << 19))
            return True
        except Exception:
            self._log("close fail", traceback.format_exc())
            return False

    def iconify(self, win):
        if not self.ok:
            return False
        try:
            self._send(win, "WM_CHANGE_STATE", 3, (1 << 20) | (1 << 19))
            self.lib.XFlush(self.dpy)
            return True
        except Exception:
            self._log("iconify fail", traceback.format_exc())
            return False

    def _strut(self, win, vals12, vals4):
        if not self.ok:
            return False
        try:
            atom = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT_PARTIAL", 0)
            vals = (ctypes.c_long * 12)(*vals12)
            self.lib.XChangeProperty(self.dpy, win, atom, 6, 32, 0,
                                     ctypes.cast(vals, ctypes.c_void_p), 12)
            atom2 = self.lib.XInternAtom(self.dpy, b"_NET_WM_STRUT", 0)
            vals2 = (ctypes.c_long * 4)(*vals4)
            self.lib.XChangeProperty(self.dpy, win, atom2, 6, 32, 0,
                                     ctypes.cast(vals2, ctypes.c_void_p), 4)
            self.lib.XFlush(self.dpy)
            return True
        except Exception:
            self._log("strut fail", traceback.format_exc())
            return False

    def strut_top(self, win, top, width):
        """顶栏占顶部空间。_NET_WM_STRUT_PARTIAL: left/right/top/bottom/..."""
        return self._strut(win, (0, 0, top, 0, 0, 0, 0, 0, 0, max(0, width - 1), 0, 0),
                           (0, 0, top, 0))

    def strut_bottom(self, win, bottom, width):
        return self._strut(win, (0, 0, 0, bottom, 0, 0, 0, 0, 0, 0,
                                0, max(0, width - 1)), (0, 0, 0, bottom))

    def strut(self, win, top, width):
        """1.34.0 menubar.py 的旧方法名，代理到 strut_top，避免改动成熟 UI 逻辑。"""
        return self.strut_top(win, top, width)


class WindowSource(object):
    """xprop 低频轮询 + 签名缓存。UI 订阅 WINDOWS_CHANGED 后只消费结果。

    不是事件驱动（DS-008 才做 X11 属性监听），但把「执行 shell 命令」限制在
    Integration 层，且签名不变时不重建 UI，避免高频刷新。
    """

    def __init__(self, commands, logger=None):
        self.commands = commands
        self._logger = logger
        self._last_sig = ""
        self._last_wins = []
        self.poll_count = 0

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    @staticmethod
    def _out(argv, commands):
        r = commands.run(argv)
        return r.out if r.ok else ""

    def list_windows(self):
        """返回 [{id, title, cls, active}]，屏蔽 DESKTOP/DOCK/SKIP_TASKBAR 等。"""
        c = self.commands
        ids = re.findall(r"0x[0-9a-fA-F]+", self._out(["xprop", "-root", "_NET_CLIENT_LIST"], c))
        if not ids:
            return []
        act = re.findall(r"0x[0-9a-fA-F]+",
                         self._out(["xprop", "-root", "_NET_ACTIVE_WINDOW"], c))
        active = act[0] if act else ""
        out = []
        for wid in ids:
            info = self._out(["xprop", "-id", wid, "WM_NAME", "WM_CLASS",
                              "_NET_WM_WINDOW_TYPE", "_NET_WM_STATE"], c)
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
                        "active": wid == active,
                        # DS-008：xprop 兼容路径也补齐状态字段，供 WindowTracker 差分
                        "minimized": "_NET_WM_STATE_HIDDEN" in info,
                        "maximized": "MAXIMIZED" in info,
                        "fullscreen": "_NET_WM_STATE_FULLSCREEN" in info,
                        "desktop": -1, "pid": 0, "app_id": "", "icon": "",
                        "type": typ.strip()})
        return out

    @staticmethod
    def signature(wins):
        return "|".join("%s:%s:%s" % (w["id"], w["title"], w["active"]) for w in wins)

    def poll(self):
        """返回 (changed, wins)。changed 为 False 时 UI 不必重建。"""
        self.poll_count += 1
        try:
            wins = self.list_windows()
        except Exception:
            self._log("window poll fail", traceback.format_exc())
            return False, self._last_wins
        sig = self.signature(wins)
        changed = sig != self._last_sig
        self._last_sig = sig
        self._last_wins = wins
        return changed, wins

    @property
    def windows(self):
        return list(self._last_wins)


class EWMHReader(object):
    """DS-008：EWMH 属性读取器，ctypes 优先（零子进程），xprop 兼容回退。

    WindowTracker 每次事件到达才调 snapshot()；不事件驱动时由低频轮询调用，
    但绝不在每帧/高频刷新里启动 shell 子进程（任务书 11 禁止事项）。
    """

    ROOT_PROPS = {
        "client_list": "_NET_CLIENT_LIST",
        "active_window": "_NET_ACTIVE_WINDOW",
        "current_desktop": "_NET_CURRENT_DESKTOP",
        "desktop_count": "_NET_NUMBER_OF_DESKTOPS",
        "desktop_names": "_NET_DESKTOP_NAMES",
    }

    def __init__(self, x11, commands, logger=None):
        self.x11 = x11
        self.fallback = WindowSource(commands, logger)
        self._logger = logger
        self.ctypes_ok = bool(x11 and x11.ok and x11.props_ok)
        self.read_count = 0
        self.fallback_count = 0
        self.last_mode = "ctypes" if self.ctypes_ok else "xprop"

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    @property
    def mode(self):
        return "ctypes" if self.ctypes_ok else "xprop"

    @staticmethod
    def _hex(wid):
        return "0x%x" % wid

    def _root32(self, key):
        vals, _names = self.x11.root_property(self.ROOT_PROPS[key])
        return vals

    # ---------- root 级 EWMH ----------
    def client_list(self):
        if self.ctypes_ok:
            vals = self._root32("client_list")
            if vals is not None:
                return [self._hex(v) for v in vals if v]
        return self._xprop_hex("_NET_CLIENT_LIST")

    def active_window(self):
        if self.ctypes_ok:
            vals = self._root32("active_window")
            if vals:
                return self._hex(vals[0])
        ids = self._xprop_hex("_NET_ACTIVE_WINDOW")
        return ids[0] if ids else ""

    def current_desktop(self):
        if self.ctypes_ok:
            vals = self._root32("current_desktop")
            if vals:
                return int(vals[0])
        return self._xprop_int("_NET_CURRENT_DESKTOP", 0)

    def desktop_count(self):
        if self.ctypes_ok:
            vals = self._root32("desktop_count")
            if vals:
                return max(1, int(vals[0]))
        n = self._xprop_int("_NET_NUMBER_OF_DESKTOPS", 0)
        return max(1, n)

    def desktop_names(self):
        if self.ctypes_ok:
            _v, text = self.x11.root_property("_NET_DESKTOP_NAMES")
            if text:
                return [x for x in text.split("\x00") if x]
        return []

    def _xprop_hex(self, prop):
        self.fallback_count += 1
        self.last_mode = "xprop"
        raw = self.fallback._out(["xprop", "-root", prop], self.fallback.commands)
        return re.findall(r"0x[0-9a-fA-F]+", raw)

    def _xprop_int(self, prop, default):
        self.fallback_count += 1
        raw = self.fallback._out(["xprop", "-root", prop], self.fallback.commands)
        m = re.search(r"=\s*(\d+)", raw)
        return int(m.group(1)) if m else default

    # ---------- 窗口级 EWMH ----------
    def window_info(self, wid):
        """统一返回 WindowTracker 需要的字典；ctypes 读不到时该窗口回退 xprop。"""
        if self.ctypes_ok:
            d = self._window_info_ctypes(wid)
            if d is not None:
                return d
        return self._window_info_xprop(wid)

    def _window_info_ctypes(self, wid):
        x = self.x11
        try:
            n = int(str(wid), 16)
        except Exception:
            return None
        if n <= 0:
            return None
        _v, wm_name = x.get_property(n, "_NET_WM_NAME")
        if wm_name is None:
            _v, wm_name = x.get_property(n, "WM_NAME")
        _v, cls_text = x.get_property(n, "WM_CLASS")
        type_vals, type_names = x.get_property(n, "_NET_WM_WINDOW_TYPE")
        state_vals, state_names = x.get_property(n, "_NET_WM_STATE")
        desk_vals, _ = x.get_property(n, "_NET_WM_DESKTOP")
        pid_vals, _ = x.get_property(n, "_NET_WM_PID")
        # 属性全空说明这不是可跟踪的托管窗口（或 ctypes 路径异常），交给 xprop 兜底
        if wm_name is None and cls_text is None and type_vals is None:
            return None
        typ = " ".join(t for t in (type_names or []) if t)
        state = " ".join(s for s in (state_names or []) if s)
        cls = (cls_text or "").replace("\x00", " ").strip()
        title = (wm_name or "").split("\x00")[0].strip()
        if any(t in typ for t in IGNORE_TYPES) or "_NET_WM_STATE_SKIP_TASKBAR" in state:
            return None
        return {
            "id": self._hex(n), "title": title or cls or "窗口", "cls": cls,
            "active": False,
            "minimized": "_NET_WM_STATE_HIDDEN" in state,
            "maximized": "_NET_WM_STATE_MAXIMIZED" in state,
            "fullscreen": "_NET_WM_STATE_FULLSCREEN" in state,
            "desktop": int(desk_vals[0]) if desk_vals else -1,
            "pid": int(pid_vals[0]) if pid_vals else 0,
            "app_id": "", "icon": "", "type": typ,
        }

    def _window_info_xprop(self, wid):
        self.fallback_count += 1
        self.last_mode = "xprop"
        info = self.fallback._out(
            ["xprop", "-id", wid, "WM_NAME", "WM_CLASS",
             "_NET_WM_WINDOW_TYPE", "_NET_WM_STATE"], self.fallback.commands)
        if not info:
            return None
        m = re.search(r"_NET_WM_WINDOW_TYPE\(ATOM\) = (.+)", info)
        typ = m.group(1) if m else ""
        if any(t in typ for t in IGNORE_TYPES) or "_NET_WM_STATE_SKIP_TASKBAR" in info:
            return None
        title = ""
        m = re.search(r'WM_NAME\((?:STRING|COMPOUND_TEXT|UTF8_STRING)\) = "?([^"\n]*)"?', info)
        if m:
            title = m.group(1).strip()
        cls = ""
        m = re.search(r'WM_CLASS\(STRING\) = (.+)', info)
        if m:
            cls = m.group(1).replace('"', " ").strip()
        return {"id": wid, "title": title or cls or "窗口", "cls": cls,
                "active": False,
                "minimized": "_NET_WM_STATE_HIDDEN" in info,
                "maximized": "MAXIMIZED" in info,
                "fullscreen": "_NET_WM_STATE_FULLSCREEN" in info,
                "desktop": -1, "pid": 0, "app_id": "", "icon": "", "type": typ.strip()}

    def snapshot(self):
        """返回 (windows, meta)。windows 已过滤 DOCK/DESKTOP/SKIP_TASKBAR 等。"""
        self.read_count += 1
        ids = self.client_list()
        active = self.active_window()
        out = []
        for wid in ids[:256]:
            d = self.window_info(wid)
            if d is None:
                continue
            d["active"] = (wid == active)
            out.append(d)
        meta = {"current_desktop": self.current_desktop(),
                "desktop_count": self.desktop_count(),
                "desktop_names": self.desktop_names(),
                "active_id": active, "mode": self.last_mode}
        return out, meta
