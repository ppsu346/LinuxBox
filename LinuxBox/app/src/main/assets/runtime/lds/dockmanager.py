#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-009 DockManager：Dock 状态管理（Desktop Core，纯标准库）。

内部状态（任务书 5.3）：
  DockState
    ├── pinnedApps    用户固定的应用
    ├── runningApps   正在运行的应用（至少有一个窗口）
    ├── activeApp     当前活动窗口所属应用
    ├── appWindows    一个应用对应的窗口列表
    └── layoutConfig  dock.json 的布局配置

严格事件驱动：只订阅 EventBus 的窗口/应用事件，从 WindowTracker 的**内存快照**
重算状态，不自行扫描进程、不执行 shell、不读 /proc 进程表。
"""
from . import eventbus as ev


class DockState(object):
    def __init__(self, pinned=None, running=None, active="", app_windows=None,
                 layout=None, version=0):
        self.pinned = list(pinned or [])
        self.running = list(running or [])
        self.active = active or ""
        self.app_windows = dict(app_windows or {})
        self.layout = dict(layout or {})
        self.version = version

    def as_dict(self):
        return {"pinned": list(self.pinned), "running": list(self.running),
                "active": self.active,
                "app_windows": dict((k, list(v)) for k, v in self.app_windows.items()),
                "layout": dict(self.layout), "version": self.version}

    def windows_for(self, app_id):
        return list(self.app_windows.get(app_id, []))


class DockManager(object):
    SUBSCRIBED = (ev.WINDOWS_CHANGED, ev.WINDOW_CREATED, ev.WINDOW_DESTROYED,
                  ev.WINDOW_ACTIVATED, ev.WINDOW_MINIMIZED, ev.WINDOW_RESTORED,
                  ev.APPLICATION_LAUNCHED, ev.REGISTRY_CHANGED, ev.CONFIG_CHANGED)

    def __init__(self, core, logger=None):
        self.core = core
        self._logger = logger
        self.state = DockState()
        self.sync_count = 0
        self.subscriptions = 0
        for name in self.SUBSCRIBED:
            try:
                if core.events.subscribe(name, self._on_event):
                    self.subscriptions += 1
            except Exception:
                pass
        self.sync()

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def _on_event(self, name, **payload):
        """事件到达 → 用 tracker 内存快照重算；不扫进程、不执行命令。"""
        self.sync(payload.get("windows"))

    def _pinned(self):
        cfg = self.core.config
        pinned = list(cfg.get("dock", "pinned", []) or []) if cfg else []
        if not pinned and self.core.app_registry:
            try:
                pinned = self.core.app_registry.default_pinned()
            except Exception:
                pinned = []
        # 只保留仍可启动的应用，避免死图标
        launcher = self.core.launcher
        if launcher:
            pinned = [a for a in pinned if launcher.launchable(a)]
        return pinned

    def _layout(self):
        cfg = self.core.config
        if not cfg:
            return {}
        d = cfg.get("dock") or {}
        return {"icon_size": d.get("icon_size"), "position": d.get("position"),
                "autohide": d.get("autohide"), "show_running": d.get("show_running")}

    def sync(self, windows=None):
        """从内存窗口快照重算 DockState；每次变化自增 version 并发 DOCK_STATE_CHANGED。"""
        if windows is None:
            windows = self.core.tracker_windows() if self.core.tracker else []
        reg = self.core.app_registry
        app_windows = {}
        active = ""
        for w in windows:
            aid = w.get("app_id") or ""
            if not aid and reg:
                try:
                    e = self.core.tracker.app_for(w) if self.core.tracker else None
                    aid = e.app_id if e else ""
                except Exception:
                    aid = ""
            key = aid or ("@wm:" + (w.get("cls") or w.get("id") or "unknown"))
            app_windows.setdefault(key, []).append(dict(w))
            if w.get("active") and aid:
                active = aid
        if not active:
            aw = self.core.tracker.active_window() if self.core.tracker else None
            if aw:
                active = aw.get("app_id", "")
        new = DockState(pinned=self._pinned(),
                        running=[k for k, v in app_windows.items() if v and not k.startswith("@wm:")],
                        active=active, app_windows=app_windows,
                        layout=self._layout(), version=self.state.version + 1)
        changed = (new.pinned != self.state.pinned or new.running != self.state.running
                   or new.active != self.state.active
                   or new.app_windows != self.state.app_windows
                   or new.layout != self.state.layout)
        self.state = new
        self.sync_count += 1
        if changed:
            try:
                self.core.events.publish(ev.DOCK_STATE_CHANGED, state=new.as_dict())
            except Exception:
                pass
        return changed

    # ---------- 查询（供 Dock UI 使用） ----------
    def is_running(self, app_id):
        return app_id in self.state.running

    def is_active(self, app_id):
        return app_id == self.state.active

    def windows_for(self, app_id):
        return self.state.windows_for(app_id)

    def active_window(self):
        return self.core.tracker.active_window() if self.core.tracker else None

    def snapshot(self):
        return self.state.as_dict()

    def diagnostics(self):
        return {"state": self.state.as_dict(), "sync_count": self.sync_count,
                "subscriptions": self.subscriptions,
                "subscribed_events": list(self.SUBSCRIBED),
                "scans_processes": False, "shell_commands": False}
