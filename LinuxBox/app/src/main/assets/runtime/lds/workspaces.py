#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-008/DS-011 WorkspaceManager：工作区观测与切换（Desktop Core）。

只做两件事：从 WindowTracker 读取 _NET_CURRENT_DESKTOP / _NET_NUMBER_OF_DESKTOPS /
_NET_DESKTOP_NAMES 的观测值；切换时发 _NET_CURRENT_DESKTOP ClientMessage 给 xfwm4。
窗口管理器仍是 xfwm4，这里不创建/销毁工作区，也不改 xfconf 配置。
"""
from . import eventbus as ev


class WorkspaceManager(object):
    def __init__(self, tracker, x11, events, logger=None):
        self.tracker = tracker
        self.x11 = x11
        self.events = events
        self._logger = logger
        self.switch_count = 0
        self.failed = 0

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def state(self):
        return self.tracker.workspace_state() if self.tracker else {}

    def names(self):
        st = self.state()
        names = list(st.get("names") or [])
        count = int(st.get("count") or 1)
        if len(names) < count:
            names += ["工作区 %d" % (i + 1) for i in range(len(names), count)]
        return names[:count]

    def switch(self, index, publish=True):
        """切到指定工作区；越界/无 X11 时安全失败，不抛异常。"""
        st = self.state()
        count = int(st.get("count") or 1)
        try:
            index = int(index)
        except Exception:
            return False
        if index < 0 or index >= count or self.x11 is None:
            return False
        ok = self.x11.set_current_desktop(index)
        if ok:
            self.switch_count += 1
            self._log("workspace switch", index)
            if publish:
                try:
                    self.events.publish(ev.WORKSPACE_CHANGED, current=index,
                                        count=count, names=self.names(), requested=True)
                except Exception:
                    pass
        else:
            self.failed += 1
        return ok

    def diagnostics(self):
        return {"state": self.state(), "names": self.names(),
                "switch_count": self.switch_count, "failed": self.failed,
                "manager": "xfwm4 (EWMH _NET_CURRENT_DESKTOP)"}
