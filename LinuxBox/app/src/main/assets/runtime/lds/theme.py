#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-017 ThemeManager：LinuxBox 自有视觉语言的主题模型（Desktop Core 层，纯标准库）。

职责边界：
  - 主题配置属于 LDS（appearance.json），不写 XFCE 的 xfconf、不替换 GTK 系统主题；
  - 产出一份 <conf_dir>/theme.css 供自研 UI（通知中心 / 控制中心 / 启动器）加载，
    系统 GTK 主题仍由 start-desktop.sh 统一管理，避免三套发行版设置入口不一致；
  - 主题加载/生成全程异常隔离，坏配置回退默认主题，不拖垮壳层；
  - 发布 THEME_CHANGED，UI 订阅后重新挂 CSS，不重启任何进程。
"""
import os
import time

from . import eventbus as ev

# 主题预设：只用 LinuxBox 自己的配色，不复制 macOS 视觉资产。
PRESETS = {
    "dark": {"label": "深色", "bg": "#0E1016", "panel": "#171B24",
             "card": "#1D222D", "text": "#F6F7F9", "dim": "#A8B0BE",
             "accent": "#F88825", "border": "#2A3140", "ok": "#50DC8C",
             "warn": "#F5C451", "error": "#F2777A"},
    "light": {"label": "浅色", "bg": "#F2F4F8", "panel": "#FFFFFF",
              "card": "#FFFFFF", "text": "#1B2030", "dim": "#5D6675",
              "accent": "#E2700F", "border": "#DCE1EA", "ok": "#1E9E62",
              "warn": "#B47B00", "error": "#D0464B"},
    "contrast": {"label": "高对比", "bg": "#000000", "panel": "#0A0A0A",
                 "card": "#111827", "text": "#FFFFFF", "dim": "#D6DEEA",
                 "accent": "#FFB020", "border": "#4B5563", "ok": "#6CFFA8",
                 "warn": "#FFD166", "error": "#FF8A8F"},
}
DEFAULT_PRESET = "dark"
CSS_NAME = "theme.css"
PRESET_LABELS = {"dark": "深色", "light": "浅色", "contrast": "高对比"}


class ThemeManager(object):
    def __init__(self, core, logger=None):
        self.core = core
        self.conf_dir = core.conf_dir if core is not None else None
        self._log = logger or (lambda *a: None)
        self.generated = False
        self.errors = []
        try:
            if core is not None and core.events:
                core.events.subscribe(ev.CONFIG_CHANGED, self._on_config_changed)
        except Exception:
            pass
        try:
            self.apply()
        except Exception as e:
            self.errors.append(type(e).__name__)
            self._log("theme apply fail", type(e).__name__)

    def _on_config_changed(self, name=None, **kw):
        # EventBus.publish 的第一个参数是事件名
        if kw.get("module") in (None, "appearance"):
            try:
                self.apply()
            except Exception as e:
                self.errors.append(type(e).__name__)

    def preset(self):
        cfg = self.core.config if self.core else None
        v = cfg.get("appearance", "preset") if cfg else None
        if v in PRESETS:
            return v
        dark = cfg.get("appearance", "dark") if cfg else None
        return DEFAULT_PRESET if dark is not False else "light"

    def accent(self):
        cfg = self.core.config if self.core else None
        return cfg.get("appearance", "accent") if cfg else ""

    def colors(self):
        c = dict(PRESETS[self.preset()])
        # 强调色是可选覆盖，只改 accent 一处，不动其它语义色
        override = {"orange": "#F88825", "blue": "#4C9BFF",
                    "green": "#43C98A", "purple": "#A98BFF"}
        a = self.accent()
        if a in override:
            c["accent"] = override[a]
        return c

    def css(self):
        """生成自研 UI 的 CSS 片段（不含窗口级 background，交给各 UI 自己挂）。"""
        c = self.colors()
        return ("""
/* LinuxBox Desktop Shell · DS-017 主题（自动生成，勿手改） */
window.lbpanel { background-color: %(bg)s; }
label.lbtitle { color: %(text)s; font-weight: bold; }
label.lbtext { color: %(text)s; }
label.lbdim { color: %(dim)s; }
box.lbcard { background-color: %(card)s; border: 1px solid %(border)s;
             border-radius: 10px; }
button.lbbtn { background: %(card)s; color: %(text)s; border: 1px solid %(border)s;
               border-radius: 9px; box-shadow: none; }
button.lbbtn:hover { background-color: %(accent)s; color: #FFFFFF; }
button.lbaccent { background: %(accent)s; color: #FFFFFF; border: none;
                  border-radius: 9px; box-shadow: none; }
label.lbok { color: %(ok)s; }
label.lbwarn { color: %(warn)s; }
label.lberror { color: %(error)s; }
""" % c).encode("utf-8")

    def apply(self):
        if not self.conf_dir:
            return False
        p = os.path.join(self.conf_dir, CSS_NAME)
        tmp = p + ".tmp-%d" % os.getpid()
        with open(tmp, "wb") as f:
            f.write(self.css())
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        os.replace(tmp, p)
        self.generated = True
        try:
            if self.core and self.core.events:
                self.core.events.publish(ev.THEME_CHANGED, preset=self.preset(),
                                         accent=self.accent(), path=p)
        except Exception:
            pass
        return True

    def set_preset(self, name):
        """走 DesktopConfig 的原子写入口，不自己直接改 JSON。"""
        cfg = self.core.config if self.core else None
        if cfg is None or name not in PRESETS:
            return {"ok": False, "reason": "bad-preset-or-config"}
        ok = cfg.set("appearance", "preset", name,
                     publish=lambda **kw: self.core.events.publish(
                         ev.CONFIG_CHANGED, section="appearance", **kw))
        return {"ok": ok, "reason": "" if ok else "write-failed"}

    def diagnostics(self):
        return {"preset": self.preset(), "presets": sorted(PRESETS),
                "accent": self.accent(), "generated": self.generated,
                "css": CSS_NAME, "errors": list(self.errors)}
