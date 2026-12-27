#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-010/011 LDS UI 公共工具（GTK3，仅 UI 层使用，不属于纯标准库 lds 包）。

- 纯 Python PNG 解码（绕开 26.04 gdk-pixbuf 的 glycin/bwrap 沙箱，与 dock.py 同源）
- 按 AppRegistry.resolve_icon 的路径加载并缩放图标
- DPI 缩放、pid 文件（供 Core.open_ui 做单实例判断）
"""
import os
import struct
import time
import zlib

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gtk, Gdk, GdkPixbuf, GLib  # noqa: E402


def make_px(conf_dir):
    """与 dock.py / menubar.py 一致的 DPI 缩放函数。"""
    v = os.environ.get("LB_DPI", "")
    if not v:
        try:
            with open(os.path.join(conf_dir, "dpi"), "r", encoding="utf-8") as f:
                v = f.read().strip()
        except Exception:
            v = ""
    try:
        d = int(v)
    except Exception:
        d = 128
    scale = max(1.0, d / 96.0)

    def px(v):
        return max(1, int(round(v * scale)))

    return px


def raw_png(path):
    """纯 Python 解 PNG（RGB/RGBA 8bit）→ GdkPixbuf，不依赖 glycin。"""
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
    for _y in range(h):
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
        base = _y * w * 4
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


def load_pixbuf(path, side):
    if not path or not os.path.isfile(path):
        return None
    pb = None
    try:
        pb = GdkPixbuf.Pixbuf.new_from_file(path)
    except Exception:
        try:
            pb = raw_png(path)
        except Exception:
            pb = None
    if pb is None:
        return None
    try:
        return pb.scale_simple(side, side, GdkPixbuf.InterpType.BILINEAR)
    except Exception:
        return None


def icon_image(path, side, fallback="application-x-executable"):
    pb = load_pixbuf(path, side)
    if pb is not None:
        return Gtk.Image.new_from_pixbuf(pb)
    img = Gtk.Image.new_from_icon_name(fallback, Gtk.IconSize.DIALOG)
    img.set_pixel_size(side)
    return img


def pid_path(conf_dir, name):
    return os.path.join(conf_dir, "." + name + ".pid")


def write_pid(conf_dir, name):
    """与 Core.open_ui 约定的格式："<pid> <epoch秒>"（时间戳用于识别残留 pid 文件）。"""
    try:
        with open(pid_path(conf_dir, name), "w", encoding="utf-8") as f:
            f.write("%d %.0f" % (os.getpid(), time.time()))
    except Exception:
        pass


def remove_pid(conf_dir, name):
    try:
        p = pid_path(conf_dir, name)
        with open(p, "r", encoding="utf-8") as f:
            parts = f.read().strip().split()
        # 1.35.0：write_pid 写的是 "<pid> <epoch>"，旧的 int() 读法必然抛异常，
        # 导致面板退出后 pid 文件一直残留（靠 /proc 校验自愈但不干净）。
        if parts and int(parts[0]) == os.getpid():
            os.remove(p)
    except Exception:
        pass


def show_fullscreen(win, name="panel"):
    """统一 LDS 全屏面板的窗口属性与显示动作（DS-012）。

    真机（Xvnc 24bit + xcompmgr）不要用 set_visual(rgba_visual)：ARGB 半透明窗口
    有概率不被合成进 VNC 帧缓冲，表现为「进程活着、窗口看不见」。这里改用
    fullscreen() + 不透明背景，并在 show_all 后 present() 强制置前。
    """
    win.set_name(name)
    win.set_decorated(False)
    win.set_keep_above(True)
    win.set_skip_taskbar_hint(True)
    win.set_skip_pager_hint(True)
    win.set_accept_focus(True)
    prov = Gtk.CssProvider()
    prov.load_from_data((
        "window#" + name + " { background-color: #0E1016; }\n"
        "label { color: #F6F7F9; }\n").encode("utf-8"))
    Gtk.StyleContext.add_provider_for_screen(
        win.get_screen(), prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
    win.fullscreen()
    win.show_all()
    win.present()
