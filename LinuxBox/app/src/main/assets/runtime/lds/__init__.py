#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""LinuxBox Desktop Shell (LDS) — 自研桌面壳层的 Desktop Core 与 Integration Layer。

分层约定（见 docs/1.35.0/DS-001-analysis.md）：
  UI Layer        : dock.py / menubar.py（GTK3，容器里已有的两个进程）
  Desktop Core    : 本包 core / config / eventbus / appregistry / launcher / status
  Integration     : lds.integration.*（X11、XFCE、Linux 命令、HostBridge、Distro）

本包**只依赖 Python 标准库**，不 import gi / GTK / X11，因此可以在没有桌面环境的
机器上完成语法检查与模块自检。任何 X11/GTK 交互都由 integration 适配层降级处理。
"""
import os

__version__ = "1.0.0"
SCHEMA_VERSION = 1

# 配置根目录。LDS_CONF_DIR 仅供自检/测试覆盖，真机恒为 /root/.config/linuxbox。
CONF_DIR = os.environ.get("LDS_CONF_DIR") or os.path.expanduser("~/.config/linuxbox")
PACKAGE_DIR = os.path.dirname(os.path.abspath(__file__))


def conf_dir():
    return CONF_DIR


def package_dir():
    return PACKAGE_DIR
