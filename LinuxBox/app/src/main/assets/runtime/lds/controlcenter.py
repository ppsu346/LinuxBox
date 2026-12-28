#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-012 ControlCenter：LinuxBox 自有控制中心的设置模型（Desktop Core 层）。

职责边界（任务书 3.5 / 第十一节）：
  - UI 只读本模型给出的 SECTIONS / items，写值只走 ControlCenter.set()；
  - 第一版只写 LDS 自己的 ~/.config/linuxbox/*.json，发布 CONFIG_CHANGED 让
    Dock / 顶栏 / Launchpad / 响应式布局消费；
  - XFCE 底层配置（xfconf / xfwm4）不直接改：由 XfceAdapter 作为明确适配层
    给出依赖结论，apply_xfce() 保留入口但第一版返回 deferred，避免不同发行版
    设置入口不一致、或误改会话组件导致桌面不可用；
  - 显示 / 系统 / Linux / 互通 / 关于 是只读信息页，数据来自 StatusProvider、
    DistroAdapter、HostBridgeAdapter 与 XFCE 探测，UI 不执行任何 shell。
"""
from . import eventbus as ev

SECTIONS = (
    ("appearance", "外观"),
    ("dock", "Dock"),
    ("desktop", "桌面"),
    ("display", "显示"),
    ("input", "输入"),
    ("system", "系统"),
    ("linux", "Linux"),
    ("interop", "互通"),
    ("about", "关于"),
)

# 可写项白名单：key -> (module, type, 可选值或范围)
# type: bool / int / str / choice；其余一律只读，杜绝 UI 任意改配置。
WRITABLE = {
    ("appearance", "dark"): ("appearance", "bool", None),
    ("appearance", "accent"): ("appearance", "choice",
                               ["", "orange", "blue", "green", "purple"]),
    ("appearance", "preset"): ("appearance", "choice",
                               ["dark", "light", "contrast"]),
    ("dock", "icon_size"): ("dock", "int", (24, 96)),
    ("dock", "autohide"): ("dock", "bool", None),
    ("dock", "position"): ("dock", "choice", ["bottom", "left", "right"]),
    ("dock", "show_running"): ("dock", "bool", None),
    ("desktop", "layout"): ("desktop", "choice", ["auto", "landscape", "portrait"]),
    ("desktop", "autofit"): ("desktop", "bool", None),
    ("input", "gestures"): ("shortcuts", "bool", None),
}

ACCENT_LABELS = {"": "跟随系统", "orange": "橙色强调", "blue": "蓝色强调",
                 "green": "绿色强调", "purple": "紫色强调"}


def _coerce(value, typ, spec):
    if typ == "bool":
        if isinstance(value, bool):
            return value
        if isinstance(value, (int, float)):
            return bool(value)
        if isinstance(value, str):
            return value.strip().lower() in ("1", "true", "yes", "on")
        raise ValueError("bad-bool")
    if typ == "int":
        v = int(value)
        lo, hi = spec
        if v < lo or v > hi:
            raise ValueError("out-of-range")
        return v
    if typ == "choice":
        v = str(value)
        if v not in spec:
            raise ValueError("not-in-options")
        return v
    if typ == "str":
        return str(value)
    raise ValueError("unknown-type")


class ControlCenter(object):
    def __init__(self, core, logger=None):
        self.core = core
        self._log = logger or (lambda *a: None)
        self.write_count = 0
        self.rejected = 0

    # ---------- UI 读模型 ----------
    def sections(self):
        return [{"id": sid, "label": label,
                 "writable": any(k[0] == sid for k in WRITABLE)}
                for sid, label in SECTIONS]

    def items(self, section):
        """返回该分类的展示项；UI 据此生成控件，不自行解释配置结构。"""
        cfg = self.core.config
        out = []
        for key, label, typ in self._schema(section):
            spec = WRITABLE.get((section, key))
            value = cfg.get(spec[0], key) if (cfg and spec) else None
            if value is None and cfg:
                from .config import DEFAULTS
                value = DEFAULTS.get(spec[0], {}).get(key) if spec else None
            it = {"key": key, "label": label, "type": typ,
                  "value": value, "writable": spec is not None,
                  "publish": ev.CONFIG_CHANGED if spec else None}
            if spec and spec[2] is not None:
                it["options"] = list(spec[2]) if isinstance(spec[2], (list, tuple)) \
                    and spec[1] != "int" else None
                if spec[1] == "int":
                    it["range"] = list(spec[2])
            out.append(it)
        return out

    @staticmethod
    def _schema(section):
        return {
            "appearance": [("dark", "深色外观", "bool"),
                           ("accent", "强调色", "choice"),
                           ("preset", "主题预设", "choice"),
                           ("theme", "GTK 主题（由启动脚本应用）", "read")],
            "dock": [("icon_size", "图标大小", "int"),
                     ("autohide", "自动隐藏", "bool"),
                     ("position", "位置", "choice"),
                     ("show_running", "显示运行指示", "bool"),
                     ("pinned", "已固定应用数", "read")],
            "desktop": [("layout", "布局模式", "choice"),
                        ("autofit", "自适应缩放", "bool"),
                        ("modules", "已启用模块", "read")],
            "display": [("geometry", "桌面分辨率", "read"),
                        ("dpi", "缩放 DPI", "read"),
                        ("orientation", "方向", "read")],
            "input": [("gestures", "启用触控手势", "bool"),
                      ("bindings", "快捷键绑定数", "read"),
                      ("gesture_map", "手势映射", "read"),
                      ("conflicts", "与 XFCE 快捷键冲突", "read")],
            "system": [("cpu", "CPU", "read"), ("memory", "内存", "read"),
                       ("storage", "存储", "read"), ("network", "网络", "read")],
            "linux": [("distro", "发行版", "read"), ("runtime", "运行时", "read"),
                      ("xfwm4", "窗口管理器", "read"), ("session", "会话", "read")],
            "interop": [("clipboard", "剪贴板互通", "read"),
                        ("files", "文件互通", "read"), ("host", "宿主状态", "read"),
                        ("interface", "互通接口版本", "read"),
                        ("host_network", "宿主网络", "read")],
            "about": [("version", "LinuxBox Desktop Shell", "read"),
                      ("schema", "配置版本", "read"), ("distro", "运行环境", "read"),
                      ("degraded", "降级模块", "read"),
                      ("theme", "当前主题", "read"),
                      ("plugins", "插件", "read"),
                      ("supervisor", "壳层监控", "read"),
                      ("notifications", "通知中心", "read")],
        }.get(section, [])

    def info(self, section):
        """只读信息页的实际值（不执行 shell）。"""
        c = self.core
        cfg = c.config
        st = c.status_provider.snapshot() if c.status_provider else {}
        linux = st.get("linux", {}) if isinstance(st, dict) else {}
        host = st.get("host", {}) if isinstance(st, dict) else {}
        disp = c.host_bridge.get_host_info() if c.host_bridge else {}
        dd = disp.get("display", {}) if isinstance(disp, dict) else {}
        lay = getattr(c, "layout", None)
        xfce = c.xfce.report() if c.xfce else {}
        comp = xfce.get("components", {}) if isinstance(xfce, dict) else {}
        mem_total = int(linux.get("mem_total") or 0)
        mem_avail = int(linux.get("mem_available") or 0)
        disk_total = int(linux.get("disk_total") or 0)
        disk_free = int(linux.get("disk_free") or 0)

        def gb(n):
            return "%.1f GB" % (n / (1024.0 ** 3)) if n else "—"

        base = {
            "display": {"geometry": str(dd.get("geom") or "—"),
                        "dpi": str(dd.get("dpi") or "—"),
                        "orientation": ("竖屏" if lay.portrait else "横屏")
                                       if lay else str(disp.get("orientation") or "—")},
            "system": {"cpu": ("%.0f%%" % linux["cpu_percent"])
                              if linux.get("cpu_percent") is not None else "—",
                       "memory": "%s / %s" % (gb(mem_total - mem_avail), gb(mem_total)),
                       "storage": "剩余 %s / %s" % (gb(disk_free), gb(disk_total)),
                       "network": str(linux.get("net_state") or "—")},
            "linux": {"distro": c.distro.flavor() if c.distro else "unknown",
                      "runtime": "proot",
                      "xfwm4": "运行中" if comp.get("xfwm4") else "未运行",
                      "session": str(xfce.get("session_owner") or "—")},
            "interop": {"clipboard": "DS-016 双向通道就绪（宿主剪贴板 / X CLIPBOARD）",
                        "files": "Android 授权共享目录：/root/传入 · /sdcard",
                        "host": "已连接" if host.get("available") else "未取得宿主状态",
                        "interface": "v%s（宿主侧 v%s）" %
                                     (disp.get("interface_version", "—"),
                                      disp.get("host_interface_version", "—")),
                        "host_network": str((disp.get("status") or {}).get("network")
                                            or "未提供")},
            "about": {"version": "v" + c.version,
                      "schema": "v%s" % c.schema_version,
                      "distro": c.distro.flavor() if c.distro else "unknown",
                      "degraded": ", ".join(k for k, v in c.modules.items()
                                            if not v.get("ok")) or "无"},
        }
        d = dict(base.get(section, {}))
        if section == "appearance":
            d["theme"] = cfg.get("appearance", "theme") if cfg else "—"
        if section == "about":
            tm = getattr(c, "themes", None)
            pm = getattr(c, "plugins", None)
            nm = getattr(c, "notifications", None)
            sup = c.supervisor_diagnostics() if hasattr(c, "supervisor_diagnostics") else {}
            d["theme"] = ("%s（%s）" % (tm.preset(), tm.accent() or "跟随系统")
                          if tm else "—")
            d["plugins"] = ("%d 个已启用 / %d 个清单" %
                            (len(pm.enabled()), len(pm.list()))) if pm else "—"
            d["notifications"] = ("%d 条 / 未读 %d" %
                                  (nm.diagnostics()["count"], nm.unread())) if nm else "—"
            comps = sup.get("components", {}) if isinstance(sup, dict) else {}
            d["supervisor"] = ("运行中 · " + ", ".join(
                "%s=%s" % (k, "正常" if v.get("running") else "缺失")
                for k, v in comps.items())) if comps else "未启动"
        if section == "dock":
            pinned = cfg.get("dock", "pinned", []) if cfg else []
            d["pinned"] = str(len(pinned) or (len(c.app_registry.default_pinned())
                                              if c.app_registry else 0))
        if section == "desktop":
            mods = cfg.get("desktop", "modules", {}) if cfg else {}
            d["modules"] = ", ".join(k for k, v in mods.items() if v) or "—"
        if section == "input":
            binds = cfg.get("shortcuts", "bindings", {}) if cfg else {}
            d["bindings"] = str(len(binds))
            sm = getattr(c, "shortcuts", None)
            if sm:
                d["gesture_map"] = ", ".join(k for k in sm.diagnostics().get("gestures", {}))
                d["conflicts"] = ", ".join(sm.conflicts().keys()) or "无"
        return d

    # ---------- UI 写入口 ----------
    def set(self, section, key, value):
        """唯一写接口：键/类型/范围白名单校验后写 LDS 配置并广播事件。"""
        spec = WRITABLE.get((section, key))
        if spec is None:
            self.rejected += 1
            return {"ok": False, "reason": "read-only-or-unknown"}
        module, typ, constraint = spec
        try:
            v = _coerce(value, typ, constraint)
        except Exception as e:
            self.rejected += 1
            return {"ok": False, "reason": type(e).__name__ + ":" + str(e)}
        cfg = self.core.config
        if cfg is None:
            return {"ok": False, "reason": "config-degraded"}
        ok = cfg.set(module, key, v,
                     publish=lambda **kw: self.core.events.publish(
                         ev.CONFIG_CHANGED, section=section, **kw))
        if ok:
            self.write_count += 1
            self._log("controlcenter set", section, key, repr(v))
        return {"ok": ok, "reason": "" if ok else "write-failed"}

    def apply_xfce(self, channel, prop, value):
        """XFCE 底层修改入口（明确适配层）：第一版只报告依赖，不执行。"""
        xfce = self.core.xfce
        if xfce is None:
            return {"ok": False, "reason": "xfce-adapter-degraded"}
        return {"ok": False, "reason": "deferred",
                "strategy": xfce.strategy(),
                "note": "第一阶段不自动改 xfconf，避免各发行版设置入口不一致"}

    def diagnostics(self):
        return {"sections": [s["id"] for s in self.sections()],
                "writable": len(WRITABLE),
                "write_count": self.write_count,
                "rejected": self.rejected,
                "xfce_deferred": True}
