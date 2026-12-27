#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 DesktopShellCore：装配 Desktop Core 与 Integration Layer 的唯一入口。

UI（dock.py / menubar.py）只通过 get_core() 拿模块，不直接 import ctypes/subprocess，
也不自己扫 .desktop、不自己启动 Linux 命令。任何模块装配失败都被隔离，
Core 仍可带着 degraded 模块继续跑，壳层异常不会拖垮 Linux Runtime。
"""
import os
import sys
import time
import traceback

from . import __version__, SCHEMA_VERSION, CONF_DIR
from . import eventbus as ev
from .config import DesktopConfig
from .integration.linuxcmd import CommandAdapter
from .integration.x11 import X11Adapter, WindowSource
from .integration.hostbridge import HostBridgeAdapter
from .integration.distro import DistroAdapter
from .integration.xfce import XfceAdapter
from .appregistry import AppRegistry
from .launcher import ApplicationLauncher
from .status import StatusProvider

_instance = None


def shell_log(conf_dir=None):
    """返回进程内共享的日志函数，落 ~/.config/linuxbox/shell.log。"""
    d = conf_dir or CONF_DIR
    try:
        os.makedirs(d, exist_ok=True)
        f = open(os.path.join(d, "shell.log"), "a", buffering=1, encoding="utf-8")
    except Exception:
        f = sys.stderr

    def log(*a):
        try:
            print(time.strftime("%H:%M:%S"), *a, file=f)
        except Exception:
            pass

    return log


class DesktopShellCore(object):
    def __init__(self, conf_dir=None):
        self.conf_dir = conf_dir or CONF_DIR
        self.version = __version__
        self.schema_version = SCHEMA_VERSION
        self.initialized = False
        self.modules = {}          # name -> {"ok": bool, "detail": str}
        self.log = shell_log(self.conf_dir)
        self.events = ev.EventBus(logger=self.log)
        self.config = None
        self.commands = None
        self.x11 = None
        self.windows = None
        self.host_bridge = None
        self.distro = None
        self.xfce = None
        self.app_registry = None
        self.launcher = None
        self.status_provider = None

    def _module(self, name, factory):
        try:
            obj = factory()
            self.modules[name] = {"ok": True, "detail": type(obj).__name__}
            return obj
        except Exception as e:
            detail = "%s: %s" % (type(e).__name__, e)
            self.modules[name] = {"ok": False, "detail": detail}
            self.log("module degraded", name, detail, traceback.format_exc())
            self.events.publish(ev.SHELL_DEGRADED, module=name, detail=detail)
            return None

    def initialize(self):
        if self.initialized:
            return self.status()
        self.config = self._module("config", lambda: DesktopConfig(self.conf_dir, self.log))
        self.commands = self._module("commands", lambda: CommandAdapter(self.log))
        self.x11 = self._module("x11", lambda: X11Adapter(self.log))
        self.windows = self._module("windows", lambda: WindowSource(self.commands, self.log))
        self.host_bridge = self._module("host_bridge",
                                        lambda: HostBridgeAdapter(self.conf_dir, None, self.log))
        self.distro = self._module("distro", lambda: DistroAdapter(self.conf_dir, self.log))
        self.xfce = self._module("xfce", lambda: XfceAdapter(self.commands, self.log))
        self.app_registry = self._module(
            "app_registry",
            lambda: AppRegistry(self.conf_dir, self.commands, self.log))
        self.launcher = self._module("launcher", lambda: ApplicationLauncher(self))
        self.status_provider = self._module("status", lambda: StatusProvider(self, self.log))
        self.initialized = True
        self.log("core initialized", "v" + self.version,
                 "degraded=", [k for k, v in self.modules.items() if not v["ok"]])
        return self.status()

    # ---------- UI 便捷接口 ----------
    def poll_windows(self):
        """UI 唯一获取窗口状态入口；变化才返回 True。"""
        if self.windows is None:
            return False, []
        changed, wins = self.windows.poll()
        if changed:
            self.events.publish(ev.WINDOWS_CHANGED, windows=wins)
        return changed, wins

    def launch(self, app_id, uris=None):
        if self.launcher is None:
            return None
        return self.launcher.launch_app(app_id, uris)

    def host_status(self):
        if self.host_bridge is None:
            return None
        return self.host_bridge.host_status()

    def linux_status(self):
        if self.status_provider is None:
            return None
        return self.status_provider.linux_status()

    def snapshot(self):
        return {
            "version": self.version,
            "schema_version": self.schema_version,
            "initialized": self.initialized,
            "conf_dir": self.conf_dir,
            "modules": dict(self.modules),
            "config": self.config.status() if self.config else {},
            "apps": len(self.app_registry.apps()) if self.app_registry else 0,
            "x11": bool(self.x11 and self.x11.ok),
            "distro": self.distro.flavor() if self.distro else "unknown",
            "events": self.events.published,
        }

    def status(self):
        return self.snapshot()

    def diagnostics(self):
        d = self.snapshot()
        try:
            d["xfce"] = self.xfce.report() if self.xfce else {}
        except Exception as e:
            d["xfce"] = {"error": str(e)}
        try:
            d["status"] = self.status_provider.snapshot() if self.status_provider else {}
        except Exception as e:
            d["status"] = {"error": str(e)}
        try:
            d["display"] = self.host_bridge.get_host_info() if self.host_bridge else {}
        except Exception as e:
            d["display"] = {"error": str(e)}
        return d

    def shutdown(self):
        """只清理 Core 自身状态；不触碰 XFCE 会话与 Linux Runtime。"""
        try:
            self.events.clear()
            self.log("core shutdown")
        except Exception:
            pass
        self.initialized = False


def get_core(conf_dir=None):
    global _instance
    if _instance is None or (conf_dir and _instance.conf_dir != conf_dir):
        _instance = DesktopShellCore(conf_dir)
        _instance.initialize()
    return _instance
