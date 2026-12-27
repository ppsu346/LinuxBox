#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-008 WindowTracker：事件驱动的窗口状态管理（Desktop Core）。

职责（任务书 5.2 / 第二阶段要求）：
  - 通过 X11/EWMH 获取窗口 ID、标题、所属应用、状态、最小化/最大化、活动窗口、工作区；
  - 差分产生 WINDOW_CREATED / WINDOW_DESTROYED / WINDOW_ACTIVATED /
    WINDOW_MINIMIZED / WINDOW_RESTORED / WINDOWS_CHANGED / WORKSPACE_CHANGED；
  - **优先事件驱动**：XSelectInput + XPending/XNextEvent 监听 root 属性与子窗口结构变化，
    没有事件时 tick() 不产生任何 shell 子进程；属性读取由 EWMHReader 走 ctypes；
  - X11 事件监听不可用时自动降级低频轮询（默认 2s），诊断里明确标注 mode=polling；
  - 不替代、不破坏 xfwm4：只读 EWMH，窗口管理动作仍由 Integration 层发 ClientMessage。

缓存有上界（MAX_TRACKED_WINDOWS），窗口销毁时同步清理 watched 集合，不无限增长。
"""
import os
import time

from . import eventbus as ev
from .integration.x11 import EWMHReader, STRUCTURE_EVENT_TYPES, ROOT_WATCH_ATOMS, \
    WINDOW_WATCH_ATOMS
from .launcher import expand_exec

MAX_TRACKED_WINDOWS = 256
DEFAULT_POLL_INTERVAL = 2.0
MIN_SNAPSHOT_INTERVAL = 0.12   # 事件风暴下限流，且不丢最后一次状态（_pending_snapshot）


class WindowTracker(object):
    def __init__(self, x11, commands, app_registry, events, config=None, logger=None,
                 poll_interval=DEFAULT_POLL_INTERVAL):
        self.x11 = x11
        self.commands = commands
        self.app_registry = app_registry
        self.events = events
        self.config = config
        self._logger = logger
        self.poll_interval = poll_interval
        self.reader = EWMHReader(x11, commands, logger)
        self.mode = "events" if (x11 and x11.ok and x11.events_ok and x11.select_root_events()) \
            else "polling"
        self._windows = []
        self._by_id = {}
        self._watched = set()
        self._active_id = ""
        self._current_desktop = 0
        self._desktop_count = 1
        self._desktop_names = []
        self._last_poll = 0.0
        self._last_snapshot = 0.0
        self._pending_snapshot = False
        self._reg_sig = None
        self._exec_index = {}
        self.event_count = 0          # 从 X11 队列取到的事件总数
        self.snapshot_count = 0
        self.published = 0
        self.started = False
        self._log("tracker init", "mode=", self.mode, "reader=", self.reader.mode)

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def _publish(self, name, **payload):
        try:
            self.events.publish(name, **payload)
            self.published += 1
        except Exception:
            pass

    # ---------- 应用反查 ----------
    def _rebuild_exec_index(self):
        idx = {}
        if self.app_registry:
            for e in self.app_registry.apps():
                try:
                    argv = expand_exec(e.exec, entry=e)
                except Exception:
                    continue
                if argv:
                    idx.setdefault(os.path.basename(argv[0]).lower(), e)
        self._exec_index = idx
        self._reg_sig = self.app_registry.signature() if self.app_registry else None

    def app_for(self, w):
        """WM_CLASS / 可执行命令名 → DesktopEntry；失败返回 None（app_id 留空）。"""
        reg = self.app_registry
        if reg is None:
            return None
        if reg.signature() != self._reg_sig:
            self._rebuild_exec_index()
        cls = (w.get("cls") or "").strip()
        candidates = []
        if cls:
            candidates.append(cls.split()[0])
            candidates.append(cls)
        title = (w.get("title") or "").strip()
        if title:
            candidates.append(title.split()[0])
        for c in candidates:
            e = reg.by_wm_class(c)
            if e is not None:
                return e
            hit = self._exec_index.get(c.lower())
            if hit is not None:
                return hit
        return None

    # ---------- 事件队列 ----------
    @staticmethod
    def _relevant(events):
        """只让真正可能改变窗口状态的事件触发一次 EWMH 快照。"""
        for e in events:
            t = e.get("type")
            if t in STRUCTURE_EVENT_TYPES:
                return True
            if t == 28:  # PropertyNotify
                name = e.get("atom_name") or ""
                if not name or name in ROOT_WATCH_ATOMS or name in WINDOW_WATCH_ATOMS:
                    return True
        return False

    def tick(self):
        """UI 的 GLib 低频定时器调用；返回本次是否发生状态变化。

        events 模式下没有事件就完全不读属性、不执行命令；polling 模式下按
        poll_interval 节流，不会把 200ms 的 tick 变成 200ms 的 xprop 轮询。
        """
        if self.mode == "events":
            try:
                events = self.x11.drain()
            except Exception:
                self._log("drain fail", "fallback to polling")
                self.mode = "polling"
                return False
            if events:
                self.event_count += len(events)
                if self._relevant(events):
                    self._pending_snapshot = True
            # 限流但不丢状态：被压住的快照留给下一个 tick，直到间隔满足
            if self._pending_snapshot:
                now = time.time()
                if now - self._last_snapshot >= MIN_SNAPSHOT_INTERVAL:
                    self._pending_snapshot = False
                    self._last_snapshot = now
                    changed, _ = self.snapshot()
                    return changed
            return False
        now = time.time()
        if now - self._last_poll < self.poll_interval:
            return False
        self._last_poll = now
        changed, _ = self.snapshot()
        return changed

    # ---------- 快照与差分 ----------
    def snapshot(self, initial=False):
        """读一次 EWMH 状态并发布差分事件；返回 (changed, windows)。"""
        wins, meta = self.reader.snapshot()
        self.snapshot_count += 1
        for w in wins:
            e = self.app_for(w)
            w["app_id"] = e.app_id if e else ""
            w["icon"] = (self.app_registry.resolve_icon(e.icon)
                         if (e and self.app_registry) else "")
        wins = wins[:MAX_TRACKED_WINDOWS]
        cur = dict((w["id"], w) for w in wins)
        prev = self._by_id
        active = meta.get("active_id", "")
        desktop = meta.get("current_desktop", 0)

        created = [cur[k] for k in cur if k not in prev]
        destroyed = [prev[k] for k in prev if k not in cur]
        activated = []
        minimized = []
        restored = []
        for k, w in cur.items():
            old = prev.get(k)
            if old is None:
                continue
            if w.get("active") and not old.get("active"):
                activated.append(w)
            if w.get("minimized") and not old.get("minimized"):
                minimized.append(w)
            if old.get("minimized") and not w.get("minimized"):
                restored.append(w)
        # 标题 / 状态 / 图标变化也算一次 WINDOWS_CHANGED
        content_changed = any(
            any(cur[k].get(f) != prev[k].get(f)
                for f in ("title", "cls", "app_id", "icon", "maximized",
                          "fullscreen", "desktop", "type"))
            for k in cur if k in prev)

        ws_changed = (desktop != self._current_desktop)
        changed = bool(created or destroyed or activated or minimized
                       or restored or content_changed or ws_changed
                       or active != self._active_id)

        old_names = list(self._desktop_names)
        self._windows, self._by_id = wins, cur
        self._active_id = active
        self._current_desktop = desktop
        self._desktop_count = meta.get("desktop_count", 1)
        self._desktop_names = meta.get("desktop_names", [])
        names_changed = old_names != self._desktop_names
        # watched 集合有上界：销毁即清理，新窗口才选 PropertyChangeMask
        self._watched &= set(cur)
        if self.mode == "events":
            for k in cur:
                if k not in self._watched:
                    try:
                        if self.x11.watch_window(int(k, 16)):
                            self._watched.add(k)
                    except Exception:
                        pass

        if not initial:
            for w in created:
                self._publish(ev.WINDOW_CREATED, window=w, app_id=w.get("app_id", ""))
                # 新建窗口若直接是活动窗口，也发一次 WINDOW_ACTIVATED，
                # 让只订阅激活事件的 DockManager 不必自己扫窗口列表。
                if w.get("active"):
                    self._publish(ev.WINDOW_ACTIVATED, window=w, app_id=w.get("app_id", ""))
            for w in destroyed:
                self._publish(ev.WINDOW_DESTROYED, window=w, app_id=w.get("app_id", ""))
            for w in activated:
                self._publish(ev.WINDOW_ACTIVATED, window=w, app_id=w.get("app_id", ""))
            for w in minimized:
                self._publish(ev.WINDOW_MINIMIZED, window=w, app_id=w.get("app_id", ""))
            for w in restored:
                self._publish(ev.WINDOW_RESTORED, window=w, app_id=w.get("app_id", ""))
            if ws_changed or names_changed:
                self._publish(ev.WORKSPACE_CHANGED, current=desktop,
                              count=self._desktop_count, names=list(self._desktop_names))
            if changed:
                self._publish(ev.WINDOWS_CHANGED, windows=list(wins))
        return changed, list(wins)

    # ---------- 查询 ----------
    @property
    def windows(self):
        return list(self._windows)

    def active_window(self):
        return self._by_id.get(self._active_id)

    def app_windows(self, app_id):
        return [w for w in self._windows if w.get("app_id") == app_id]

    def windows_on(self, desktop):
        return [w for w in self._windows
                if w.get("desktop") in (-1, 0xFFFFFFFF, desktop)]

    def workspace_state(self):
        return {"current": self._current_desktop, "count": self._desktop_count,
                "names": list(self._desktop_names),
                "name": (self._desktop_names[self._current_desktop]
                         if self._current_desktop < len(self._desktop_names)
                         else "主桌面")}

    def state(self):
        return {"mode": self.mode, "reader_mode": self.reader.mode,
                "event_count": self.event_count, "snapshots": self.snapshot_count,
                "published": self.published, "windows": len(self._windows),
                "watched": len(self._watched), "active_id": self._active_id,
                "workspace": self.workspace_state(),
                "poll_interval": self.poll_interval,
                "min_snapshot_interval": MIN_SNAPSHOT_INTERVAL,
                "pending_snapshot": self._pending_snapshot,
                "fallback_reads": self.reader.fallback_count,
                "started": self.started}

    def start(self):
        if self.started:
            return
        self.started = True
        try:
            self.snapshot(initial=True)
            self._last_snapshot = time.time()
            self._log("tracker start", "windows=", len(self._windows),
                      "desktop=", self._current_desktop, "mode=", self.mode)
        except Exception:
            import traceback
            self._log("tracker start fail", traceback.format_exc())
