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
from .windowtracker import WindowTracker
from .workspaces import WorkspaceManager
from .dockmanager import DockManager
from .controlcenter import ControlCenter
from .notifications import NotificationCenter
from .theme import ThemeManager
from .plugins import PluginManager

_instance = None

# DS-010/011/012：按需启动的 LDS UI 进程（由 Integration 层 spawn，UI 不自己执行命令）
UI_SCRIPTS = {"launchpad": "launchpad.py", "overview": "overview.py",
              "controlcenter": "controlcenter.py", "notifications": "notifications.py"}
UI_EVENTS = {"launchpad": ev.UI_OPEN_LAUNCHPAD,
             "overview": ev.UI_OPEN_OVERVIEW,
             "controlcenter": ev.UI_OPEN_CONTROL_CENTER,
             "notifications": ev.UI_OPEN_NOTIFICATION_CENTER}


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
        self.tracker = None
        self.workspaces = None
        self.dock_manager = None
        self.control_center = None
        self.layout = None          # DS-013 ResponsiveLayout
        self.shortcuts = None       # DS-014 ShortcutManager
        self.notifications = None   # DS-015 NotificationCenter
        self.themes = None          # DS-017 ThemeManager
        self.plugins = None         # DS-017 PluginManager
        self._ui_last_open = {}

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
                                        lambda: HostBridgeAdapter(self.conf_dir, None,
                                                                  self.log, self.commands))
        self.distro = self._module("distro", lambda: DistroAdapter(self.conf_dir, self.log))
        self.xfce = self._module("xfce", lambda: XfceAdapter(self.commands, self.log))
        self.app_registry = self._module(
            "app_registry",
            lambda: AppRegistry(self.conf_dir, self.commands, self.log))
        self.launcher = self._module("launcher", lambda: ApplicationLauncher(self))
        self.status_provider = self._module("status", lambda: StatusProvider(self, self.log))
        # DS-008：事件驱动窗口跟踪。构造里就选好 root 事件掩码，装配失败自动降级。
        self.tracker = self._module(
            "tracker",
            lambda: WindowTracker(self.x11, self.commands, self.app_registry,
                                  self.events, self.config, self.log))
        self.workspaces = self._module(
            "workspaces", lambda: WorkspaceManager(self.tracker, self.x11,
                                                   self.events, self.log))
        self.dock_manager = self._module("dock_manager", lambda: DockManager(self, self.log))
        # DS-012：控制中心设置模型（只写 LDS 配置，XFCE 底层由适配层管理）
        self.control_center = self._module("control_center",
                                          lambda: ControlCenter(self, self.log))
        # DS-013 / DS-014：延迟装配，模块缺失时 Core 仍带 degraded 继续跑
        try:
            from .layout import ResponsiveLayout
            self.layout = self._module("layout", lambda: ResponsiveLayout(self, self.log))
        except Exception as e:
            self.log("module optional layout", type(e).__name__)
        try:
            from .shortcuts import ShortcutManager
            self.shortcuts = self._module("shortcuts", lambda: ShortcutManager(self, self.log))
        except Exception as e:
            self.log("module optional shortcuts", type(e).__name__)
        # DS-015 / DS-017：通知中心、主题、插件（纯标准库，装配失败自动降级）
        self.notifications = self._module("notifications",
                                          lambda: NotificationCenter(self, self.log))
        self.themes = self._module("themes", lambda: ThemeManager(self, self.log))
        self.plugins = self._module("plugins", lambda: PluginManager(self, self.log))
        if self.tracker:
            self.tracker.start()
        self.initialized = True
        self.log("core initialized", "v" + self.version,
                 "degraded=", [k for k, v in self.modules.items() if not v["ok"]],
                 "tracker=", self.tracker.state()["mode"] if self.tracker else "none")
        # 桌面就绪通知（dedupe 保证多进程初始化只留一条），以及插件的声明式启动钩子
        self.notify("LinuxBox 桌面已就绪", "桌面壳层已启动，通知中心与主题系统可用",
                    source="shell", level="info", ttl=1800)
        self.plugin_tick()
        return self.status()

    # ---------- UI 便捷接口 ----------
    def poll_windows(self):
        """兼容入口：优先用事件驱动 tracker（内部已发布差分事件）。"""
        if self.tracker is not None:
            return self.tracker.tick(), self.tracker.windows
        if self.windows is None:
            return False, []
        changed, wins = self.windows.poll()
        if changed:
            self.events.publish(ev.WINDOWS_CHANGED, windows=wins)
        return changed, wins

    def tracker_tick(self):
        """UI 的 GLib 低频定时器只调这里；没有 X11 事件时不产生任何子进程。"""
        if self.tracker is None:
            return False
        return self.tracker.tick()

    def tracker_windows(self):
        return self.tracker.windows if self.tracker else []

    def layout_tick(self):
        """DS-013：UI 定时调用，只读 geom/dpi 两个小文件；变化才发 LAYOUT_CHANGED。"""
        return self.layout.tick() if self.layout else False

    def layout_params(self):
        return self.layout.params() if self.layout else {}

    def action_tick(self):
        """DS-014：消费宿主侧动作请求（手势/快捷键），只走 ShortcutManager 白名单。"""
        if not self.host_bridge or not self.shortcuts:
            return False
        try:
            action = self.host_bridge.take_action()
            if not action:
                return False
            return self.shortcuts.execute(action, source="host")
        except Exception:
            return False

    def dock_state(self):
        return self.dock_manager.snapshot() if self.dock_manager else {}

    # ---------- DS-015：通知中心 ----------
    def notify(self, title, body="", **kw):
        """Core 统一通知入口；UI 只调这里，不直接碰通知文件。"""
        return self.notifications.post(title, body, **kw) if self.notifications else None

    def notification_tick(self):
        return self.notifications.tick() if self.notifications else False

    def notification_unread(self):
        return self.notifications.unread() if self.notifications else 0

    def run_notification_action(self, nid):
        """通知上的动作只交给 ShortcutManager 白名单执行，UI 不执行命令。"""
        if not self.notifications or not self.shortcuts:
            return False
        item = self.notifications.get(nid)
        if not item or not item.get("action"):
            return False
        self.notifications.mark_read(nid)
        return self.shortcuts.execute(item["action"], source="notification:" + nid)

    def open_notification_center(self):
        return self.open_ui("notifications")

    # ---------- DS-016：HostBridge 桌面集成 ----------
    def host_capabilities(self):
        return self.host_bridge.get_host_info() if self.host_bridge else {}

    def clipboard_read(self):
        return self.host_bridge.read_clipboard() if self.host_bridge else None

    def clipboard_write(self, text):
        return bool(self.host_bridge and self.host_bridge.write_clipboard(text))

    def import_file(self, path):
        return self.host_bridge.import_file(path) if self.host_bridge else \
            {"ok": False, "reason": "hostbridge-degraded"}

    def export_file(self, path):
        return self.host_bridge.export_file(path) if self.host_bridge else \
            {"ok": False, "reason": "hostbridge-degraded"}

    def send_host_notification(self, text):
        """给 Android 宿主发一条提示；同时留一条 LDS 通知便于桌面内查看。"""
        ok = bool(self.host_bridge and self.host_bridge.send_notification(text))
        self.notify(text, "已请求在 Android 宿主显示提示", source="host",
                    level="info", ttl=600)
        return ok

    # ---------- DS-017：主题与插件 ----------
    def theme_css(self):
        return self.themes.css() if self.themes else b""

    def set_theme_preset(self, name):
        return self.themes.set_preset(name) if self.themes else \
            {"ok": False, "reason": "theme-manager-degraded"}

    def plugin_tick(self):
        """消费插件的声明式启动钩子；坏插件在 PluginManager 里已被隔离。"""
        if not self.plugins:
            return False
        cfg = self.config
        if cfg and not cfg.get("plugins", "enabled", True):
            return False
        if cfg and not cfg.get("plugins", "allow_startup", True):
            return False
        changed = self.plugins.tick()
        done = False
        try:
            for hook in self.plugins.hooks("notification"):
                n = hook["notification"]
                self.notify(n["title"], n.get("body", ""), source="plugin",
                            level=n.get("level", "info"), ttl=1800)
                done = True
        except Exception as e:
            self.log("plugin hook fail", type(e).__name__)
        return changed or done

    # ---------- DS-018：壳层监控诊断 ----------
    def supervisor_diagnostics(self):
        import json as _json
        try:
            with open(os.path.join(self.conf_dir, "supervisor.json"),
                      "r", encoding="utf-8") as f:
                return _json.load(f)
        except Exception:
            return {}

    # ---------- DS-010/011：按需 UI 进程 ----------
    @staticmethod
    def _ui_alive(pid, script):
        """用 /proc/<pid>/cmdline 确认 pid 确实是我们的 UI 脚本，避免 pid 复用误判。"""
        if pid <= 0:
            return False
        try:
            with open("/proc/%d/cmdline" % pid, "rb") as f:
                return script.encode("utf-8") in f.read(4096)
        except Exception:
            try:
                os.kill(pid, 0)
                return True
            except Exception:
                return False

    def open_ui(self, name):
        """启动一个 LDS UI 进程；同名实例已存在时直接返回 None（不重复开窗）。

        argv 只含 python3 + 脚本路径，经 ApplicationLauncher → CommandAdapter.spawn
        （shell=False）。UI 脚本自己负责写/删 pid 文件，退出不影响 Runtime。
        """
        fn = UI_SCRIPTS.get(name)
        if not fn:
            return None
        path = os.path.join(self.conf_dir, fn)
        if not os.path.isfile(path):
            self.log("open_ui missing", fn)
            return None
        pidf = os.path.join(self.conf_dir, "." + name + ".pid")
        # 进程内节流：触控连点不会开出多个面板
        now = time.time()
        if now - self._ui_last_open.get(name, 0) < 1.5:
            return None
        try:
            parts = open(pidf, "r", encoding="utf-8").read().strip().split()
            old = int(parts[0])
            ts = float(parts[1]) if len(parts) > 1 else 0.0
            # 1.35.0-r1（DS-005-01）：进程仍活着且命令行匹配就认定实例存活，
            # 时间戳只作诊断，不能因 PID 文件过期而重复开窗
            if self._ui_alive(old, fn):
                return None
        except Exception:
            pass
        py = self.commands.available("python3") if self.commands else None
        r = self.launcher.launch_argv([py or "python3", path],
                                      reason="lds-open-" + name)
        if r is not None and r.ok:
            self._ui_last_open[name] = now
            try:
                with open(pidf, "w", encoding="utf-8") as f:
                    f.write("%d %.0f" % (r.pid, now))
            except Exception:
                pass
            self.events.publish(UI_EVENTS.get(name, ev.UI_OPEN_OVERVIEW),
                                pid=r.pid, argv=[py or "python3", path])
            self.log("open_ui", name, "pid=", r.pid)
        return r

    def open_launchpad(self):
        return self.open_ui("launchpad")

    def open_overview(self):
        return self.open_ui("overview")

    def open_control_center(self):
        return self.open_ui("controlcenter")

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
            "x11_events": bool(self.x11 and self.x11.events_ok),
            "tracker_mode": self.tracker.mode if self.tracker else "none",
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
        try:
            d["tracker"] = self.tracker.state() if self.tracker else {}
        except Exception as e:
            d["tracker"] = {"error": str(e)}
        try:
            d["workspaces"] = self.workspaces.diagnostics() if self.workspaces else {}
        except Exception as e:
            d["workspaces"] = {"error": str(e)}
        try:
            d["dock_manager"] = self.dock_manager.diagnostics() if self.dock_manager else {}
        except Exception as e:
            d["dock_manager"] = {"error": str(e)}
        try:
            d["control_center"] = self.control_center.diagnostics() if self.control_center else {}
        except Exception as e:
            d["control_center"] = {"error": str(e)}
        try:
            d["layout"] = self.layout.state() if self.layout else {}
        except Exception as e:
            d["layout"] = {"error": str(e)}
        try:
            d["shortcuts"] = self.shortcuts.diagnostics() if self.shortcuts else {}
        except Exception as e:
            d["shortcuts"] = {"error": str(e)}
        try:
            d["notifications"] = self.notifications.diagnostics() if self.notifications else {}
        except Exception as e:
            d["notifications"] = {"error": str(e)}
        try:
            d["themes"] = self.themes.diagnostics() if self.themes else {}
        except Exception as e:
            d["themes"] = {"error": str(e)}
        try:
            d["plugins"] = self.plugins.diagnostics() if self.plugins else {}
        except Exception as e:
            d["plugins"] = {"error": str(e)}
        try:
            d["host_bridge"] = self.host_bridge.diagnostics() if self.host_bridge else {}
        except Exception as e:
            d["host_bridge"] = {"error": str(e)}
        try:
            d["supervisor"] = self.supervisor_diagnostics()
        except Exception as e:
            d["supervisor"] = {"error": str(e)}
        try:
            d["eventbus"] = {"published": self.events.published,
                             "subscribers": self.events.subscribers(),
                             "errors": len(self.events.errors)}
        except Exception as e:
            d["eventbus"] = {"error": str(e)}
        try:
            d["x11_adapter"] = {
                "ok": bool(self.x11 and self.x11.ok),
                "events_ok": bool(self.x11 and self.x11.events_ok),
                "props_ok": bool(self.x11 and self.x11.props_ok),
                "error_handler": bool(self.x11 and self.x11.error_handler_installed),
                "x_errors": self.x11._x_errors if self.x11 else 0,
            }
        except Exception as e:
            d["x11_adapter"] = {"error": str(e)}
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
