#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-014 ShortcutManager：外接键盘快捷键与触控手势的动作表（Desktop Core 层）。

纪律（任务书 6.1 / 6.3 / 第十一节禁止事项）：
  - 动作只映射到 Core 已有能力（open_ui / launch / workspaces.switch），
    不自己执行 shell、不改 xfconf、不新起一套全局按键抓取服务；
  - 手势与快捷键可配置、可关闭（shortcuts.json），关闭时不消费任何动作；
  - 与 XFCE 原生快捷键的潜在冲突只做报告，不擅自改写 XFCE 配置；
  - 触控手势的实际识别在 Android 侧 DesktopActivity/GestureConfig（既有框架），
    本模块通过 HostBridgeAdapter.request("gesture") 复用既有请求通道。
"""
from . import eventbus as ev

# 动作 -> 简要说明。execute() 只认这些动作，杜绝任意命令注入。
ACTIONS = {
    "launcher": "打开应用启动器",
    "search": "全局应用搜索（启动器搜索框）",
    "switch-window": "窗口切换 / 窗口概览",
    "overview": "窗口概览",
    "show-desktop": "显示桌面（最小化所有窗口）",
    "control-center": "控制中心",
    "notifications": "通知中心",
    "terminal": "打开终端",
    "workspace-next": "下一个工作区",
    "workspace-prev": "上一个工作区",
    "layout-refresh": "重排布局",
}

# 与 XFCE 原生快捷键可能撞车的组合（只报告，不自动改 xfconf）
XFCE_CONFLICTS = {
    "Super+Tab": "xfwm4 的窗口切换",
    "Alt+Tab": "xfwm4 的窗口切换",
    "Super+d": "xfwm4 显示桌面",
    "Super+comma": "无（LinuxBox 独有）",
    "Super": "xfce4-appfinder / 应用菜单",
}

# 手势名 -> 动作。Android 侧识别手势后把名字交给 Core，UI 不参与命令执行。
GESTURES = {
    "three-up": "overview",
    "three-left": "workspace-prev",
    "three-right": "workspace-next",
    "three-down": "show-desktop",
    "two-tap": "switch-window",
}

# 默认快捷键（shortcuts.json 的 bindings，由 DesktopConfig 提供）
DEFAULT_BINDINGS = {
    "Super": "launcher",
    "Super+space": "search",
    "Super+Tab": "switch-window",
    "Super+d": "show-desktop",
    "Super+comma": "control-center",
    "Super+n": "notifications",
    "Alt+Tab": "switch-window",
    "Ctrl+Alt+t": "terminal",
}


class ShortcutManager(object):
    def __init__(self, core, logger=None):
        self.core = core
        self._log = logger or (lambda *a: None)
        self.executed = 0
        self.rejected = 0

    # ---------- 配置 ----------
    def bindings(self):
        cfg = self.core.config
        b = cfg.get("shortcuts", "bindings", {}) if cfg else {}
        return dict(b) if isinstance(b, dict) else dict(DEFAULT_BINDINGS)

    def gestures_enabled(self):
        cfg = self.core.config
        if cfg is None:
            return True
        v = cfg.get("shortcuts", "gestures", None)
        return True if v is None else bool(v)

    def set_binding(self, combo, action):
        """自定义快捷键：组合键与动作都要在白名单内，写 shortcuts.json。"""
        cfg = self.core.config
        if cfg is None:
            return {"ok": False, "reason": "config-degraded"}
        if not combo or action not in ACTIONS:
            self.rejected += 1
            return {"ok": False, "reason": "bad-combo-or-action"}
        b = self.bindings()
        b[str(combo)] = action
        ok = cfg.set("shortcuts", "bindings", b,
                     publish=lambda **kw: self.core.events.publish(
                         ev.CONFIG_CHANGED, section="input", **kw))
        return {"ok": ok, "reason": "" if ok else "write-failed"}

    def conflicts(self):
        return dict((c, XFCE_CONFLICTS[c]) for c in self.bindings()
                    if c in XFCE_CONFLICTS)

    # ---------- 动作执行 ----------
    def resolve(self, combo):
        return self.bindings().get(str(combo))

    def handle_key(self, combo):
        action = self.resolve(combo)
        if not action:
            return False
        return self.execute(action, source="key:" + str(combo))

    def handle_gesture(self, gesture):
        """Android 侧手势识别结果入口；关闭手势或未知手势一律不消费。"""
        if not self.gestures_enabled():
            self.rejected += 1
            return False
        action = GESTURES.get(str(gesture))
        if not action:
            return False
        return self.execute(action, source="gesture:" + str(gesture))

    def execute(self, action, source="unknown"):
        """把动作翻译成 Core 能力调用；不执行 shell、不改 XFCE 配置。"""
        if action not in ACTIONS:
            self.rejected += 1
            return False
        c = self.core
        ok = False
        try:
            if action in ("launcher", "search"):
                ok = c.open_launchpad() is not None
            elif action in ("switch-window", "overview"):
                ok = c.open_overview() is not None
            elif action == "control-center":
                ok = c.open_control_center() is not None
            elif action == "notifications":
                ok = c.open_notification_center() is not None
            elif action == "terminal":
                r = c.launch("lb-term")
                ok = bool(r and r.ok)
            elif action == "show-desktop":
                ok = self._show_desktop()
            elif action in ("workspace-next", "workspace-prev"):
                ok = self._switch_workspace(1 if action.endswith("next") else -1)
            elif action == "layout-refresh":
                ok = c.layout_tick()
        except Exception as e:
            self._log("shortcut exec fail", action, type(e).__name__)
            ok = False
        if ok:
            self.executed += 1
        else:
            self.rejected += 1
        try:
            c.events.publish(ev.GESTURE_ACTION, action=action, source=source, ok=ok)
        except Exception:
            pass
        self._log("shortcut", action, source, "ok=", ok)
        return ok

    def _show_desktop(self):
        """显示桌面：通过 X11Adapter 发 _NET_SHOWING_DESKTOP，仍由 xfwm4 执行。"""
        x = self.core.x11
        if x is None or not x.ok:
            return False
        try:
            return bool(x.set_showing_desktop(True))
        except Exception:
            return False

    def _switch_workspace(self, delta):
        wm = self.core.workspaces
        if wm is None:
            return False
        st = wm.state()
        cur = int(st.get("current") or 0)
        count = int(st.get("count") or 1)
        if count <= 1:
            return False
        return bool(wm.switch((cur + delta) % count))

    def request_gesture_panel(self):
        """复用既有 HostBridge 请求通道，让 App 打开触控手势面板。"""
        hb = self.core.host_bridge
        return bool(hb and hb.request("gesture"))

    def diagnostics(self):
        return {"actions": len(ACTIONS), "gestures": dict(GESTURES),
                "bindings": len(self.bindings()), "conflicts": self.conflicts(),
                "gestures_enabled": self.gestures_enabled(),
                "executed": self.executed, "rejected": self.rejected}
