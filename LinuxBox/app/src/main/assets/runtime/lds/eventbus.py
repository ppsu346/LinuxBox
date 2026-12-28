#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 EventBus：进程内事件总线。

要求：订阅者抛异常不得影响其它订阅者，也不得拖垮 UI；支持弱引用避免持有窗口对象；
事件名统一常量，避免各处拼字符串。
"""
import threading
import traceback
import weakref

# 事件名常量（第一阶段用到的一部分先定义，后续 DS-008/009 直接补）
APPLICATION_LAUNCHED = "ApplicationLaunched"
APPLICATION_LAUNCH_FAILED = "ApplicationLaunchFailed"
APPLICATION_EXITED = "ApplicationExited"
WINDOW_CREATED = "WindowCreated"
WINDOW_DESTROYED = "WindowDestroyed"
WINDOW_ACTIVATED = "WindowActivated"
WINDOW_MINIMIZED = "WindowMinimized"
WINDOW_RESTORED = "WindowRestored"
WINDOWS_CHANGED = "WindowsChanged"
WORKSPACE_CHANGED = "WorkspaceChanged"
DOCK_STATE_CHANGED = "DockStateChanged"
UI_OPEN_LAUNCHPAD = "UiOpenLaunchpad"
UI_OPEN_OVERVIEW = "UiOpenOverview"
UI_OPEN_CONTROL_CENTER = "UiOpenControlCenter"
UI_OPEN_NOTIFICATION_CENTER = "UiOpenNotificationCenter"
LAYOUT_CHANGED = "LayoutChanged"        # DS-013 响应式布局档位变化
GESTURE_ACTION = "GestureAction"        # DS-014 手势/快捷键动作
STATUS_UPDATED = "StatusUpdated"
CONFIG_CHANGED = "ConfigChanged"
REGISTRY_CHANGED = "RegistryChanged"
SHELL_DEGRADED = "ShellDegraded"
# DS-015 通知中心
NOTIFICATION_POSTED = "NotificationPosted"
NOTIFICATION_DISMISSED = "NotificationDismissed"
NOTIFICATIONS_CHANGED = "NotificationsChanged"
# DS-016 宿主互通
HOST_STATUS_CHANGED = "HostStatusChanged"
# DS-017 主题与插件
THEME_CHANGED = "ThemeChanged"
PLUGIN_CHANGED = "PluginChanged"
# DS-018 壳层监控
SHELL_COMPONENT_RESTARTED = "ShellComponentRestarted"

ALL_EVENTS = tuple(v for k, v in list(globals().items())
                   if k.isupper() and isinstance(v, str) and k != "ALL_EVENTS")


class EventBus(object):
    def __init__(self, logger=None):
        self._subs = {}
        self._lock = threading.RLock()
        self._logger = logger
        self.errors = []          # 最近 50 条订阅者异常，供诊断
        self.published = 0

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def subscribe(self, name, handler, weak=False):
        """weak=True 时对绑定方法用 WeakMethod，避免 UI 窗口被总线强引用住。"""
        if not callable(handler):
            return False
        if weak:
            try:
                ref = (weakref.WeakMethod(handler) if hasattr(handler, "__self__")
                       else weakref.ref(handler))
            except Exception:
                ref = handler
        else:
            ref = handler
        with self._lock:
            self._subs.setdefault(name, []).append((ref, weak))
        return True

    def unsubscribe(self, name, handler):
        with self._lock:
            lst = self._subs.get(name, [])
            self._subs[name] = [x for x in lst if self._resolve(x) is not handler]
            return True

    @staticmethod
    def _resolve(item):
        ref, weak = item
        return ref() if weak else ref

    def publish(self, name, **payload):
        """逐个投递；单个订阅者异常被隔离。返回成功投递数量。"""
        with self._lock:
            items = list(self._subs.get(name, ()))
            self.published += 1
        delivered = 0
        dead = []
        for item in items:
            fn = self._resolve(item)
            if fn is None:
                dead.append(item)
                continue
            try:
                fn(name, **payload)
                delivered += 1
            except Exception:
                msg = "%s: %s" % (name, traceback.format_exc().strip().splitlines()[-1])
                self.errors.append(msg)
                del self.errors[:-50]
                self._log("eventbus subscriber error", msg)
        if dead:
            with self._lock:
                lst = self._subs.get(name, [])
                self._subs[name] = [x for x in lst if x not in dead]
        return delivered

    def subscribers(self, name=None):
        with self._lock:
            if name is None:
                return dict((k, len(v)) for k, v in self._subs.items())
            return len(self._subs.get(name, ()))

    def clear(self):
        with self._lock:
            self._subs.clear()
