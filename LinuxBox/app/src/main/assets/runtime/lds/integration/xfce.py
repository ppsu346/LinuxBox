#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-007 XFCE Adapter：组件探测、依赖报告与渐进替换策略。

第一阶段的硬约束（任务书第十节）：
  - 保留 xfwm4、xfce4-session、xfdesktop、Thunar；
  - 不新增关闭 xfce4-panel 的行为（现有 startdock.sh 的停用是既有行为）；
  - 关闭任何组件前必须确认托盘 / 会话 / 工作区依赖 —— 本模块只给结论，不自动执行。
"""
import os

KEEP = ("xfwm4", "xfce4-session", "xfdesktop", "thunar")
OPTIONAL = ("xfce4-panel", "xfsettingsd")


class XfceAdapter(object):
    def __init__(self, commands, logger=None):
        self.commands = commands
        self._logger = logger
        self.ok = True

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def probe(self, name):
        r = self.commands.run(["pgrep", "-x", name], timeout=2)
        return bool(r.ok and r.out.strip())

    def components(self):
        return dict((n, self.probe(n)) for n in KEEP + OPTIONAL)

    def report(self):
        """给 DesktopShellCore.status() 与诊断文件用的可读报告。"""
        comp = self.components()
        # 托盘：xfce4-panel 承担系统托盘；它已经不在运行（既有状态），
        # 但需要明确记录，避免后续阶段误以为可以随便操作会话组件。
        tray_owner = "xfce4-panel" if comp.get("xfce4-panel") else "none"
        workarea = "strut(lds)" if comp.get("xfwm4") else "unknown"
        return {
            "components": comp,
            "tray_owner": tray_owner,
            "session_owner": "start-desktop.sh" if comp.get("xfwm4") else "unknown",
            "workarea_owner": workarea,
            "dependencies": {
                "xfwm4": "窗口管理器 / _NET_WORKAREA / 最大化，必须保留",
                "xfce4-session": "会话生命周期，必须保留",
                "xfdesktop": "桌面图标、壁纸与右键菜单，第一阶段保留",
                "thunar": "文件管理器 D-Bus 服务，必须保留",
                "xfce4-panel": "系统托盘；停用为既有行为，第一阶段不新增关闭动作",
            },
            "can_disable_panel": False,      # 第一阶段不据此自动关闭
            "can_disable_xfdesktop": False,  # 第一阶段不替换桌面图标层
            "strategy": "DS-1.0: keep wm/session/desktop/thunar; UI 只做叠加与 strut",
        }

    def strategy(self):
        return {"keep": list(KEEP), "do_not_disable": ["xfce4-panel", "xfdesktop"],
                "phase": "DS-1.0", "replace_later": ["xfce4-panel", "xfdesktop"]}
