#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-017 PluginManager：声明式插件系统（Desktop Core 层，纯标准库）。

安全边界（任务书 11 / 十二.3）：
  - 插件是 **JSON 清单**，不 import、不 exec 任意 Python 代码，避免 VM 兼容前引入
    不可控的执行入口；能力只从 CAPABILITIES 白名单里挑；
  - 每个清单独立 try/except 校验，坏文件只记录 diagnostics 并跳过，不影响其它插件；
  - 清单名严格限 [A-Za-z0-9_-]，杜绝路径穿越；目录与文件大小都有上界；
  - 插件产生的效果只能是白名单能力（当前为 notification hook），由 Core 统一执行，
    插件自己拿不到 Core 对象、不能启动进程。
"""
import json
import os
import re
import time

from . import eventbus as ev

PLUGIN_DIR = "plugins"
CAPABILITIES = frozenset(["notification", "status", "theme"])
NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}$")
MAX_FILE = 8192
MAX_PLUGINS = 32
MAX_TITLE = 120
MAX_BODY = 500
LEVELS = ("info", "warn", "error")


class PluginManager(object):
    def __init__(self, core, logger=None):
        self.core = core
        self.conf_dir = core.conf_dir if core is not None else None
        self._log = logger or (lambda *a: None)
        self._stamp = None
        self._last_check = 0.0
        self._plugins = []
        self.errors = []
        self._fired = set()       # 已触发过 startup hook 的插件，防止每轮重复发通知
        if self.conf_dir:
            try:
                os.makedirs(os.path.join(self.conf_dir, PLUGIN_DIR), exist_ok=True)
            except Exception:
                pass
            self.reload()

    def dir(self):
        return os.path.join(self.conf_dir, PLUGIN_DIR)

    def _manifest_path(self, name):
        return os.path.join(self.dir(), name + ".json")

    @staticmethod
    def _validate(name, data):
        if not NAME_RE.match(name):
            raise ValueError("bad-name")
        if not isinstance(data, dict):
            raise ValueError("root-not-object")
        ver = str(data.get("version", "1.0"))
        if len(ver) > 24:
            raise ValueError("bad-version")
        caps = data.get("capabilities", [])
        if not isinstance(caps, list) or any(c not in CAPABILITIES for c in caps):
            raise ValueError("bad-capabilities")
        out = {"name": name, "version": ver, "capabilities": list(caps),
               "enabled": bool(data.get("enabled", True)),
               "path": ""}
        n = data.get("notification")
        if n is not None:
            if not isinstance(n, dict) or "notification" not in caps:
                raise ValueError("bad-notification")
            title = str(n.get("title", ""))[:MAX_TITLE].strip()
            if not title:
                raise ValueError("empty-title")
            level = n.get("level", "info")
            if level not in LEVELS:
                raise ValueError("bad-level")
            out["notification"] = {"title": title,
                                   "body": str(n.get("body", ""))[:MAX_BODY].strip(),
                                   "level": level}
        return out

    def reload(self):
        """重扫清单目录；每个文件独立隔离，任一异常不影响其它插件。"""
        self.errors = []
        found = []
        try:
            names = sorted(os.listdir(self.dir()))[:MAX_PLUGINS * 2]
        except Exception as e:
            self.errors.append("listdir:" + type(e).__name__)
            names = []
        for fn in names:
            if not fn.endswith(".json") or len(found) >= MAX_PLUGINS:
                continue
            name = fn[:-5]
            if not NAME_RE.match(name):
                self.errors.append("skip:" + fn)
                continue
            p = self._manifest_path(name)
            try:
                if os.path.getsize(p) > MAX_FILE:
                    raise ValueError("too-large")
                with open(p, "r", encoding="utf-8") as f:
                    data = json.load(f)
                m = self._validate(name, data)
                m["path"] = p
                found.append(m)
            except Exception as e:
                self.errors.append("%s:%s" % (fn, type(e).__name__))
                self._log("plugin invalid", fn, type(e).__name__)
        self._plugins = found
        self._stamp = self._stat()
        self._last_check = time.time()
        return list(self._plugins)

    def _stat(self):
        """每个清单的 mtime/size 签名，原地修改已有 JSON 也能被感知（无子进程）。"""
        try:
            entries = []
            for n in sorted(os.listdir(self.dir())):
                if not n.endswith(".json"):
                    continue
                try:
                    st = os.stat(os.path.join(self.dir(), n))
                    entries.append((n, st.st_mtime_ns, st.st_size))
                except Exception:
                    pass
            return tuple(entries)
        except Exception:
            return ()

    def tick(self):
        now = time.time()
        if now - self._last_check < 1.0:
            return False
        self._last_check = now
        if self._stat() == self._stamp:
            return False
        self.reload()
        self._publish()
        return True

    def _publish(self):
        try:
            self.core.events.publish(ev.PLUGIN_CHANGED, count=len(self._plugins))
        except Exception:
            pass

    def list(self):
        return [dict((k, v) for k, v in p.items() if k != "path") for p in self._plugins]

    def enabled(self):
        return [p for p in self._plugins if p["enabled"]]

    def hooks(self, kind="notification"):
        """返回可执行的声明式 hook；Core 才能把它们翻译成实际动作。"""
        out = []
        for p in self.enabled():
            if kind == "notification" and p.get("notification") and "notification" in p["capabilities"]:
                if p["name"] in self._fired:
                    continue
                self._fired.add(p["name"])
                out.append({"plugin": p["name"], "notification": dict(p["notification"])})
        return out

    def set_enabled(self, name, flag):
        """开关插件：只改清单里的 enabled 字段，原子替换；不写任意路径。"""
        if not NAME_RE.match(str(name)):
            return {"ok": False, "reason": "bad-name"}
        p = self._manifest_path(str(name))
        try:
            with open(p, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict):
                raise ValueError("root-not-object")
            data["enabled"] = bool(flag)
            tmp = p + ".tmp-%d" % os.getpid()
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(data, f, ensure_ascii=False, indent=2, sort_keys=True)
                f.write("\n")
            os.replace(tmp, p)
        except Exception as e:
            return {"ok": False, "reason": type(e).__name__}
        self.reload()
        self._publish()
        return {"ok": True, "reason": ""}

    def diagnostics(self):
        return {"dir": PLUGIN_DIR, "count": len(self._plugins),
                "enabled": len(self.enabled()), "capabilities": sorted(CAPABILITIES),
                "max_plugins": MAX_PLUGINS, "errors": list(self.errors),
                "fired": sorted(self._fired)}
