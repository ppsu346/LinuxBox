#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 X11/EWMH Adapter + WindowSource。

从 1.34.0 的 dock.py / menubar.py 里抽出的成熟实现（ctypes X11 + xprop 枚举），
合并为一份；UI 只通过 Core 拿 X11Adapter 与 WindowSource，不自己 import ctypes/subprocess。

第一阶段仍是低频轮询兼容方案（任务书允许）；事件驱动的属性监听属于 DS-008。
"""
import ctypes
import ctypes.util
import re
import traceback

# 不该出现在任务栏/窗口列表里的窗口类型
IGNORE_TYPES = ("_NET_WM_WINDOW_TYPE_DESKTOP", "_NET_WM_WINDOW_TYPE_DOCK",
                "_NET_WM_WINDOW_TYPE_TOOLBAR", "_NET_WM_WINDOW_TYPE_MENU",
                "_NET_WM_WINDOW_TYPE_SPLASH", "_NET_WM_WINDOW_TYPE_DROPDOWN_MENU",
                "_NET_WM_WINDOW_TYPE_POPUP_MENU", "_NET_WM_WINDOW_TYPE_TOOLTIP",
                "_NET_WM_WINDOW_TYPE_NOTIFICATION")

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

    def __init__(self, logger=None):
        self.ok = False
        self._logger = logger
        self.lib = None
        self.dpy = None
        self.root = 0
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
            self.ok = True
        except Exception:
            self._log("X11 init fail", traceback.format_exc())

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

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
                        "active": wid == active})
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
