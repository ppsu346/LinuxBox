#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-004 ApplicationLauncher：按 Desktop Entry 规范启动应用。

关键约束（任务书 5.1 / 11 禁止事项）：
  - Exec 必须按规范解析成 **argv 列表**，禁止拼成 shell 字符串执行；
  - 处理 field codes、TryExec、Terminal、Hidden/NoDisplay（后三项在 AppRegistry 已过滤）；
  - 所有子进程创建都经过 Integration 层的 CommandAdapter.spawn（shell=False）。
"""
import os
import re
import shlex

from . import eventbus as ev

# Desktop Entry Spec field codes
FIELD_RE = re.compile(r"%([fFuUdDnNivmck%])")
DROP_CODES = frozenset("dDnNvm")   # 已废弃/不支持，删除该参数


class LaunchResult(object):
    def __init__(self, ok=False, pid=0, argv=None, app_id="", reason=""):
        self.ok = ok
        self.pid = pid
        self.argv = argv or []
        self.app_id = app_id
        self.reason = reason

    def as_dict(self):
        return {"ok": self.ok, "pid": self.pid, "argv": self.argv,
                "app_id": self.app_id, "reason": self.reason}

    def __repr__(self):
        return "<LaunchResult ok=%s pid=%s reason=%s>" % (self.ok, self.pid, self.reason)


def split_exec(exec_str):
    """按 Desktop Entry 的引号/转义规则切词，不经过 shell。"""
    try:
        return shlex.split(exec_str, posix=True)
    except ValueError:
        return [x for x in exec_str.split() if x]


def expand_exec(exec_str, entry=None, uris=None, files=None, icon=None,
                name=None, desktop_path=None):
    """把 Exec 展开为 argv 列表。

    uris/files 为可选的打开文件/URL；没有时 %f/%F/%u/%U 所在参数被删除
    （符合规范：应用不接受文件参数时不该把占位符原样传过去）。
    """
    uris = list(uris or [])
    files = list(files or [])
    if not uris:
        uris = list(files)
    icon = icon if icon is not None else (entry.icon if entry else "")
    name = name if name is not None else (entry.name if entry else "")
    desktop_path = desktop_path or (entry.path if entry else "")

    def _one(code):
        if code == "%":
            return "%"
        if code in DROP_CODES:
            return ""
        if code == "f" or code == "u":
            src = files if code == "f" else uris
            return src[0] if len(src) == 1 else ""
        if code == "F" or code == "U":
            src = files if code == "F" else uris
            return " ".join(src)
        if code == "i":
            return icon
        if code == "c":
            return name
        if code == "k":
            return desktop_path
        return ""

    argv = []
    for tok in split_exec(exec_str):
        if tok == "%i":
            if icon:
                argv.extend(["--icon", icon])
            continue
        if tok == "%F" or tok == "%U":
            src = files if tok == "%F" else uris
            argv.extend(src)
            continue
        if FIELD_RE.fullmatch(tok):
            v = _one(tok[1])
            if v:
                argv.append(v)
            continue
        if not FIELD_RE.search(tok):
            argv.append(tok)
            continue
        # 形如 --title=%c / --file=%f：在 token 内部替换
        expanded = FIELD_RE.sub(lambda m: _one(m.group(1)), tok)
        # 被删掉的占位符若让参数变成 "--opt=" 这类空值，去掉它
        if expanded and not expanded.endswith("="):
            argv.append(expanded)
    return [a for a in argv if a != ""]


def terminal_argv(commands, argv):
    """Terminal=true 时用一个终端包住 argv；xterm 是 proot 里唯一可靠的。"""
    xterm = commands.available("xterm") if commands else None
    if xterm:
        return [xterm, "-e"] + list(argv)
    xfce = commands.available("xfce4-terminal") if commands else None
    if xfce:
        return [xfce, "-x"] + list(argv)
    return None


class ApplicationLauncher(object):
    def __init__(self, core):
        self.core = core
        self.launch_count = 0
        self.failed = 0

    def _log(self, *a):
        try:
            self.core.log(*a)
        except Exception:
            pass

    def _publish(self, event, **kw):
        try:
            self.core.events.publish(event, **kw)
        except Exception:
            pass

    def build_argv(self, app_id, uris=None):
        """按 Desktop Entry 规范构造 argv（不执行）。Dock 用它判断应用是否真的可用。"""
        reg = self.core.app_registry
        e = reg.get(app_id) if reg else None
        if e is None:
            return None
        argv = expand_exec(e.exec, entry=e, uris=uris)
        if e.terminal:
            argv = terminal_argv(self.core.commands, argv)
        return argv or None

    def launchable(self, app_id):
        argv = self.build_argv(app_id)
        if not argv:
            return False
        exe = argv[0]
        if os.path.isabs(exe):
            return os.path.isfile(exe) and os.access(exe, os.X_OK)
        return bool(self.core.commands.available(exe))

    def launch_app(self, app_id, uris=None):
        reg = self.core.app_registry
        e = reg.get(app_id) if reg else None
        if e is None:
            self.failed += 1
            r = LaunchResult(app_id=app_id or "", reason="app-not-found")
            self._publish(ev.APPLICATION_LAUNCH_FAILED, app_id=app_id, reason=r.reason)
            return r
        argv = self.build_argv(app_id, uris)
        if argv is None:
            self.failed += 1
            r = LaunchResult(app_id=app_id, reason="no-argv")
            return r
        if not argv:
            self.failed += 1
            r = LaunchResult(app_id=app_id, reason="empty-argv")
            return r
        ok, pid = self.core.commands.spawn(argv)
        if ok:
            self.launch_count += 1
            self._log("launch", app_id, "pid=", pid, "argv=", argv[:4])
            self._publish(ev.APPLICATION_LAUNCHED, app_id=app_id, pid=pid, argv=argv)
            self._remember(app_id)
        else:
            self.failed += 1
            self._publish(ev.APPLICATION_LAUNCH_FAILED, app_id=app_id, reason="spawn-failed")
        return LaunchResult(ok=ok, pid=pid, argv=argv, app_id=app_id,
                            reason="" if ok else "spawn-failed")

    def launch_argv(self, argv, reason="ui-action"):
        """UI 的少量非 .desktop 动作（如重启壳层）也走 adapter，禁止 shell=True。"""
        if not argv or not isinstance(argv, (list, tuple)):
            return LaunchResult(reason="bad-argv")
        ok, pid = self.core.commands.spawn(list(argv))
        self._log("launch-argv", reason, "ok=", ok, "pid=", pid)
        return LaunchResult(ok=ok, pid=pid, argv=list(argv), reason="" if ok else "spawn-failed")

    def _remember(self, app_id):
        """最近使用写进 launcher.json（配置系统负责原子写）。"""
        try:
            cfg = self.core.config
            if not cfg:
                return
            recent = list(cfg.get("launcher", "recent", []) or [])
            if app_id in recent:
                recent.remove(app_id)
            recent.insert(0, app_id)
            cfg.set("launcher", "recent", recent[:20])
        except Exception:
            pass
