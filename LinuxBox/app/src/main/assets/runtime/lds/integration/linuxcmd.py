#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 Linux Command Adapter：唯一允许创建子进程的入口。

- run()   只读命令（xprop/xwininfo/wmctrl/pgrep/xfconf-query…），命令白名单 + 超时；
- spawn() 启动应用，只接受 argv 列表，shell=False、start_new_session=True；
- 任何调用都有超时或立即返回，UI 线程不会被卡死；
- 不提供 shell 字符串执行接口（禁止 UI 直接拼 shell）。
"""
import os
import subprocess
import time

ALLOWED_COMMANDS = frozenset([
    "xprop", "xwininfo", "wmctrl", "xdotool", "xfconf-query", "pgrep",
    "xdpyinfo", "xrandr", "xrdb", "xsetroot", "update-desktop-database",
])


class CommandResult(object):
    def __init__(self, ok=False, rc=-1, out="", err="", elapsed_ms=0, reason=""):
        self.ok = ok
        self.rc = rc
        self.out = out
        self.err = err
        self.elapsed_ms = elapsed_ms
        self.reason = reason

    def as_dict(self):
        return {"ok": self.ok, "rc": self.rc, "out": self.out, "err": self.err,
                "elapsed_ms": self.elapsed_ms, "reason": self.reason}

    def __repr__(self):
        return "<CommandResult ok=%s rc=%s reason=%s>" % (self.ok, self.rc, self.reason)


class CommandAdapter(object):
    def __init__(self, logger=None, default_timeout=4.0):
        self._logger = logger
        self.default_timeout = default_timeout
        self.run_count = 0
        self.rejected = 0

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    @staticmethod
    def allowed(argv):
        if not argv or not isinstance(argv, (list, tuple)):
            return False
        return os.path.basename(str(argv[0])) in ALLOWED_COMMANDS

    def run(self, argv, timeout=None):
        """执行只读命令；返回 CommandResult，任何异常都转成结果，不向上抛。"""
        t0 = time.time()
        if not self.allowed(argv):
            self.rejected += 1
            return CommandResult(reason="not-in-whitelist", elapsed_ms=0)
        self.run_count += 1
        try:
            p = subprocess.run(list(argv), stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, shell=False,
                               timeout=timeout or self.default_timeout)
            return CommandResult(
                ok=(p.returncode == 0), rc=p.returncode,
                out=p.stdout.decode("utf-8", "replace"),
                err=p.stderr.decode("utf-8", "replace"),
                elapsed_ms=int((time.time() - t0) * 1000))
        except subprocess.TimeoutExpired:
            return CommandResult(reason="timeout", elapsed_ms=int((time.time() - t0) * 1000))
        except FileNotFoundError:
            return CommandResult(reason="not-found", elapsed_ms=int((time.time() - t0) * 1000))
        except Exception as e:
            return CommandResult(reason="error:" + type(e).__name__,
                                 elapsed_ms=int((time.time() - t0) * 1000))

    def spawn(self, argv, env=None, cwd=None):
        """启动应用进程。只接受 argv 列表，禁止 shell=True。返回 (ok, pid)。"""
        if not argv or not isinstance(argv, (list, tuple)):
            return False, 0
        argv = [str(x) for x in argv]
        e = None
        if env:
            e = dict(os.environ)
            e.update(dict((str(k), str(v)) for k, v in env.items()))
        try:
            p = subprocess.Popen(argv, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                                 start_new_session=True, shell=False, env=e, cwd=cwd)
            return True, p.pid
        except Exception as ex:
            self._log("spawn fail", argv[0], type(ex).__name__)
            return False, 0

    def available(self, name):
        """只查 PATH，不执行命令。"""
        for d in os.environ.get("PATH", "/usr/bin:/bin:/usr/sbin").split(":"):
            p = os.path.join(d, name)
            if os.path.isfile(p) and os.access(p, os.X_OK):
                return p
        return None
