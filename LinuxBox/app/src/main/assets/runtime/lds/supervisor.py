#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-018 DesktopShellSupervisor：只监控/重启壳层 UI 组件，不碰 Linux Runtime。

与 start-desktop.sh 看门狗的关系（避免重复拉起两个 Dock）：
  - 看门狗每 20s 检查 menubar.py，缺失时跑 startdock.sh（会重启 Dock + 顶栏）；
  - Supervisor 每 8s 用 /proc 无子进程扫描，只补「单个组件崩溃」的缺口；
  - 一旦发现 startdock.sh 正在运行，或目标脚本已有活进程，一律不动手；
  - 25s 冷却 + 10 分钟最多 3 次重启，防抖动；Xvnc/Xtigervnc 都不在时直接退出，
    不给新会话补出第二套桌面。

明确禁止：kill proot / Xvnc / xfwm4 / xfdesktop、调用 RuntimeManager、重启会话。
"""
import json
import os
import sys
import time

from . import eventbus as ev
from .integration.linuxcmd import CommandAdapter

COMPONENTS = {
    "dock": ("dock.py", "dock.pid"),
    "menubar": ("menubar.py", "menubar.pid"),
}
CHECK_INTERVAL = 8.0
COOLDOWN = 25.0
MAX_RESTARTS = 3
WINDOW = 600.0
DIAG = "supervisor.json"
LOG = "supervisor.log"


def _proc_pids():
    try:
        return [n for n in os.listdir("/proc") if n.isdigit()]
    except Exception:
        return []


def scan_process(fragment):
    """无子进程地扫描 /proc/<pid>/cmdline，跳过僵尸（DS-009 同类约束）。"""
    out = []
    frag = fragment.encode("utf-8")
    for pid in _proc_pids():
        try:
            with open("/proc/%s/stat" % pid, "rb") as f:
                if f.read(64).split()[2] in (b"Z", b"X"):
                    continue
            with open("/proc/%s/cmdline" % pid, "rb") as f:
                if frag in f.read(4096):
                    out.append(int(pid))
        except Exception:
            continue
    return out


class DesktopShellSupervisor(object):
    def __init__(self, conf_dir, logger=None, commands=None, events=None):
        self.conf_dir = conf_dir
        self.log = logger or (lambda *a: None)
        self.commands = commands or CommandAdapter(logger=logger)
        self.events = events
        self.restarts = []          # 最近重启时间戳（有界窗口）
        self.checks = 0
        self.restart_count = 0
        self.last_state = None
        try:
            os.makedirs(conf_dir, exist_ok=True)
        except Exception:
            pass

    # ---------- 状态 ----------
    def _pid_file(self, name):
        return os.path.join(self.conf_dir, COMPONENTS[name][1])

    def _read_pid(self, name):
        try:
            return int(open(self._pid_file(name), "r", encoding="utf-8")
                       .read().strip().split()[0])
        except Exception:
            return 0

    def check(self):
        self.checks += 1
        startdock = scan_process("startdock.sh")
        xvnc = scan_process("Xvnc") or scan_process("Xtigervnc")
        state = {"timestamp": int(time.time()), "checks": self.checks,
                 "startdock_running": bool(startdock), "xvnc_running": bool(xvnc),
                 "restarts": self.restart_count, "components": {}}
        for name, (script, _) in COMPONENTS.items():
            pids = scan_process(script)
            state["components"][name] = {
                "script": script, "running": bool(pids), "pids": pids[:8],
                "pid_file": self._read_pid(name),
                "pid_ok": self._read_pid(name) in pids if pids else False,
            }
        self.last_state = state
        return state

    def _write_diag(self, state):
        p = os.path.join(self.conf_dir, DIAG)
        tmp = p + ".tmp-%d" % os.getpid()
        try:
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(state, f, ensure_ascii=False, indent=2, sort_keys=True)
                f.write("\n")
            os.replace(tmp, p)
        except Exception:
            pass

    def _env(self):
        e = {"DISPLAY": ":1", "PYTHONPATH": self.conf_dir,
             "GLYCIN_DISABLE_SANDBOX": "i-know-the-risks"}
        for key, var in (("dpi", "LB_DPI"), ("geom", "LB_GEOM"),
                         ("system", "LB_SYSTEM"), ("gdk-scale", "GDK_DPI_SCALE")):
            try:
                with open(os.path.join(self.conf_dir, key), "r", encoding="utf-8") as f:
                    v = f.read(256).strip()
                if v:
                    e[var] = v
            except Exception:
                pass
        return e

    # ---------- 单组件恢复 ----------
    def restart(self, name, state=None):
        if name not in COMPONENTS:
            return {"ok": False, "reason": "unknown-component"}
        st = state or self.check()
        if not st["xvnc_running"]:
            return {"ok": False, "reason": "x-server-gone"}
        if st["startdock_running"]:
            return {"ok": False, "reason": "watchdog-active"}
        comp = st["components"][name]
        if comp["running"]:
            return {"ok": False, "reason": "already-running"}
        now = time.time()
        self.restarts = [t for t in self.restarts if now - t < WINDOW]
        if self.restarts and now - self.restarts[-1] < COOLDOWN:
            return {"ok": False, "reason": "cooldown"}
        if len(self.restarts) >= MAX_RESTARTS:
            return {"ok": False, "reason": "restart-budget-exhausted"}
        script = comp["script"]
        path = os.path.join(self.conf_dir, script)
        if not os.path.isfile(path):
            return {"ok": False, "reason": "script-missing"}
        py = self.commands.available("python3") or "python3"
        ok, pid = self.commands.spawn([py, path], env=self._env())
        if not ok:
            return {"ok": False, "reason": "spawn-failed"}
        # 与 startdock.sh 的 pid 文件格式保持一致：只写 pid，看门狗要 kill "$(cat ...)"
        try:
            with open(self._pid_file(name), "w", encoding="utf-8") as f:
                f.write("%d\n" % pid)
        except Exception:
            pass
        self.restarts.append(now)
        self.restart_count += 1
        self.log("supervisor restart", name, "pid=", pid)
        self._publish(name, pid)
        return {"ok": True, "pid": pid, "reason": ""}

    def _publish(self, name, pid):
        try:
            if self.events:
                self.events.publish(ev.SHELL_COMPONENT_RESTARTED,
                                    component=name, pid=pid)
        except Exception:
            pass

    def tick(self):
        """一轮检查：写诊断、按需补起缺失组件；绝不触碰 XFCE / Runtime。"""
        st = self.check()
        self._write_diag(st)
        if not st["xvnc_running"] or st["startdock_running"]:
            return st
        for name in COMPONENTS:
            if not st["components"][name]["running"]:
                self.restart(name, st)
        return st


def _file_logger(conf_dir):
    try:
        f = open(os.path.join(conf_dir, LOG), "a", buffering=1, encoding="utf-8")
    except Exception:
        f = sys.stderr

    def log(*a):
        try:
            print(time.strftime("%H:%M:%S"), *a, file=f)
        except Exception:
            pass

    return log


def main():
    """常驻监督进程：由 startdock.sh 以 `python3 -m lds.supervisor` 拉起。"""
    from . import CONF_DIR
    conf = os.environ.get("LDS_CONF_DIR") or CONF_DIR
    log = _file_logger(conf)
    pidf = os.path.join(conf, "supervisor.pid")
    # 单实例：pid 文件里的进程还活着且不是自己，说明已有监督进程在跑
    def _cmdline(pid):
        try:
            with open("/proc/%d/cmdline" % pid, "rb") as f:
                return f.read().replace(b"\0", b" ").decode("utf-8", "replace")
        except Exception:
            return ""

    # 1.35.0-r1（DS-018-01）：PID 可能已被复用，必须核对命令行
    try:
        old = int(open(pidf, "r", encoding="utf-8").read().strip().split()[0])
        if old != os.getpid() and "lds.supervisor" in _cmdline(old):
            log("supervisor already running", old)
            return 0
    except Exception:
        pass
    try:
        with open(pidf, "w", encoding="utf-8") as f:
            f.write("%d\n" % os.getpid())
    except Exception:
        pass
    try:
        sup = DesktopShellSupervisor(conf, logger=log, events=ev.EventBus(logger=log))
        log("supervisor start", "pid=", os.getpid())
        while True:
            try:
                st = sup.tick()
                if not st["xvnc_running"]:
                    log("supervisor X gone, exit")
                    break
            except Exception as e:
                log("supervisor tick fail", type(e).__name__)
            time.sleep(CHECK_INTERVAL)
    finally:
        # 1.35.0-r1（DS-018-01）：退出时删除自己的 PID 文件，且只删属于自己的
        try:
            cur = int(open(pidf, "r", encoding="utf-8").read().strip().split()[0])
            if cur == os.getpid():
                os.unlink(pidf)
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
