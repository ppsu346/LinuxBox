#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Integration Layer：所有 Linux 侧底层操作的唯一出口。

UI 不得直接 subprocess / ctypes 操作 X11；Core 也不直接拼 shell 命令。
本层每个适配器都在依赖缺失时安全降级（ok=False / 返回空），不抛异常到 UI 线程。
"""
from . import linuxcmd, x11, hostbridge, distro, xfce  # noqa: F401

__all__ = ["linuxcmd", "x11", "hostbridge", "distro", "xfce"]
