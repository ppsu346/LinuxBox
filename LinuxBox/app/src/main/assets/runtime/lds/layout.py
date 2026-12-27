#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-013 ResponsiveLayout：横竖屏与自适应布局（Desktop Core 层）。

三档布局（任务书第七节）：wide / standard / portrait。
只依据 conf_dir 里的 geom 与 dpi 文件做判断，相对布局、不硬编码显示分辨率、
不启动 shell 子进程、不重启 Linux Runtime；档位变化时发布 LAYOUT_CHANGED。

geom/dpi 由 start-desktop.sh 每次启动时写入 ~/.config/linuxbox/，
所以转屏后桌面画布尺寸一变，这里下一次 tick() 就能感知并通知 UI 重排，
UI 只更新布局参数，不重新创建桌面会话。
"""
import os

from . import eventbus as ev

# 档位阈值用「短边 + 宽高比」而非固定像素，避免硬编码某一台平板分辨率
WIDE_MIN_SHORT = 900          # 短边 >= 900 且横屏 → 宽屏
STANDARD_MIN_SHORT = 600      # 短边 >= 600 → 标准平板
PORTRAIT_RATIO = 1.15        # h/w 超过此值视为竖屏

# 每档的布局参数（相对值，UI 按 DPI 缩放函数换算成像素）
PRESETS = {
    "wide": {"dock_icon": 44, "dock_position": "bottom", "topbar_height": 34,
             "topbar_gap": 14, "grid_cols": 8, "card_cols": 5,
             "touch_min": 44, "margin": 36},
    "standard": {"dock_icon": 38, "dock_position": "bottom", "topbar_height": 30,
                 "topbar_gap": 10, "grid_cols": 6, "card_cols": 4,
                 "touch_min": 44, "margin": 28},
    "portrait": {"dock_icon": 34, "dock_position": "bottom", "topbar_height": 28,
                 "topbar_gap": 8, "grid_cols": 4, "card_cols": 3,
                 "touch_min": 48, "margin": 20},
}


def classify(width, height, override="auto"):
    """返回 (tier, portrait)。override 是 desktop.json 的 layout 用户偏好。"""
    portrait = height > width * PORTRAIT_RATIO
    short = min(width, height)
    long_ = max(width, height)
    if override == "landscape":
        portrait = False
    elif override == "portrait":
        portrait = True
    if portrait:
        return "portrait", True
    if short >= WIDE_MIN_SHORT and long_ >= short * 1.4:
        return "wide", False
    if short >= STANDARD_MIN_SHORT:
        return "standard", False
    return "portrait", False   # 极小画布也按紧凑竖屏档处理


class ResponsiveLayout(object):
    def __init__(self, core, logger=None):
        self.core = core
        self._log = logger or (lambda *a: None)
        self.tier = "standard"
        self.portrait = False
        self.width = 0
        self.height = 0
        self.dpi = 128
        self.scale = 1.0
        self.changes = 0
        self._stamp = None
        self.refresh(publish=False)

    def _read(self):
        d = self.core.conf_dir
        try:
            with open(os.path.join(d, "geom"), "r", encoding="utf-8") as f:
                g = f.read().strip().lower().split("x")
            w, h = int(g[0]), int(g[1])
        except Exception:
            w = h = 0
        try:
            with open(os.path.join(d, "dpi"), "r", encoding="utf-8") as f:
                dpi = int(f.read().strip())
        except Exception:
            dpi = 128
        return w, h, dpi

    def override(self):
        cfg = self.core.config
        return cfg.get("desktop", "layout", "auto") if cfg else "auto"

    def refresh(self, publish=True):
        """重读事实并按需广播；返回是否发生档位/尺寸变化。"""
        w, h, dpi = self._read()
        tier, portrait = classify(w, h, self.override()) if w and h else ("standard", False)
        changed = (tier != self.tier or portrait != self.portrait
                   or (w, h, dpi) != (self.width, self.height, self.dpi))
        self.tier, self.portrait = tier, portrait
        self.width, self.height, self.dpi = w, h, dpi
        self.scale = max(1.0, dpi / 96.0)
        if changed:
            self.changes += 1
            if publish and self.core.events:
                self.core.events.publish(
                    ev.LAYOUT_CHANGED, tier=tier, portrait=portrait,
                    width=w, height=h, dpi=dpi, params=self.params())
            self._log("layout changed", tier, "portrait=", portrait,
                      "geom=", "%dx%d" % (w, h), "dpi=", dpi)
        return changed

    def tick(self):
        """UI 低频定时器调用：只读两个小文件，无事件时零子进程。"""
        try:
            return self.refresh()
        except Exception:
            return False

    def params(self):
        p = dict(PRESETS.get(self.tier, PRESETS["standard"]))
        p["tier"] = self.tier
        p["portrait"] = self.portrait
        p["geometry"] = "%dx%d" % (self.width, self.height)
        p["dpi"] = self.dpi
        p["scale"] = self.scale
        p["safe_top"] = int(24 * self.scale)
        p["safe_bottom"] = int(24 * self.scale)
        p["touch_min_px"] = int(p["touch_min"] * self.scale)
        return p

    def state(self):
        return {"tier": self.tier, "portrait": self.portrait,
                "geometry": "%dx%d" % (self.width, self.height),
                "dpi": self.dpi, "scale": round(self.scale, 3),
                "changes": self.changes, "override": self.override()}

    def diagnostics(self):
        return self.state()
